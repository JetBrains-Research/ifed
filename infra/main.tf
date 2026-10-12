terraform {
  required_version = ">= 1.0.0"
  required_providers {
    google      = { source = "hashicorp/google", version = "7.15.0" }
    google-beta = { source = "hashicorp/google-beta", version = "7.15.0" }
    time        = { source = "hashicorp/time", version = "0.12.1" }
    random      = { source = "hashicorp/random", version = "3.6.3" }
    null        = { source = "hashicorp/null", version = "3.2.3" }
  }
  backend "gcs" {
    bucket = "ifed-tfstate"
    # prefix provided via -backend-config
  }
}

locals {
  project                  = "jetbrains-fed-compute"
  region                   = "europe-west4"
  product                  = "ifed"
  kube_subnet_cidr         = "10.0.0.0/20"
  kube_pods_cidr           = "10.4.0.0/14"
  kube_services_cidr       = "10.8.0.0/20"
  kube_pods_range_name     = "pods"
  kube_services_range_name = "services"

  services = ["assigner", "driver", "executor", "meter", "api-gate", "temporal", "agent-hive", "oauth-forward", "oauth-bearer", "oauth-apikey"]
}

provider "google" {
  project = local.project
  region  = local.region
}

provider "google-beta" {
  project = local.project
  region  = local.region
}

module "artifact_registry" {
  source        = "./modules/artifact-registry"
  project       = local.project
  location      = local.region
  repository_id = local.product
}

output "artifact_registry" {
  description = "Artifact registry"
  value = {
    name = module.artifact_registry.name
    url  = module.artifact_registry.repository_url
  }
}

module "vpc" {
  source              = "./modules/vpc"
  project             = local.project
  region              = local.region
  environment         = var.environment
  product             = local.product
  subnet_cidr         = local.kube_subnet_cidr
  pods_cidr           = local.kube_pods_cidr
  services_cidr       = local.kube_services_cidr
  pods_range_name     = local.kube_pods_range_name
  services_range_name = local.kube_services_range_name
}

output "vpc" {
  description = "VPC"
  value = {
    name                = module.vpc.vpc_name
    subnet_name         = module.vpc.subnet_name
    pods_range_name     = module.vpc.pods_range_name
    services_range_name = module.vpc.services_range_name
  }
}

module "kube_cluster" {
  source                     = "./modules/kube-cluster"
  name                       = "${local.product}-${var.environment}"
  location                   = var.kube_zone
  project                    = local.project
  node_count                 = var.kube_node_count
  autoscaling                = var.kube_autoscaling
  machine_type               = var.kube_machine_type
  disk_size_gb               = var.kube_disk_size_gb
  network                    = module.vpc.vpc_name
  subnetwork                 = module.vpc.subnet_name
  environment                = var.environment
  pods_range_name            = module.vpc.pods_range_name
  services_range_name        = module.vpc.services_range_name
  master_authorized_networks = var.master_authorized_networks
  master_ipv4_cidr_block     = var.kube_master_ipv4_cidr_block
  enable_binary_auth         = var.enable_binary_auth
}

output "kube_cluster" {
  description = "Kube cluster"
  value = {
    name     = module.kube_cluster.name
    location = module.kube_cluster.location
  }
}

module "service_identity" {
  for_each = toset(local.services)

  source       = "./modules/workload-identity"
  project      = local.project
  product      = local.product
  environment  = var.environment
  service_name = each.key
}

resource "google_project_iam_member" "oauth_apikey_keys_viewer" {
  project = local.project
  role    = "roles/serviceusage.apiKeysViewer"
  member  = "serviceAccount:${module.service_identity["oauth-apikey"].service_account_email}"
}

output "service_identity" {
  description = "Service identity"
  value = {
    for service in local.services : service => {
      name  = module.service_identity[service].service_account_name
      email = module.service_identity[service].service_account_email
    }
  }
}

module "cert_manager_identity" {
  source                   = "./modules/workload-identity"
  project                  = local.project
  product                  = local.product
  environment              = var.environment
  service_name             = "cert-manager"
  namespace                = "cert-manager"
  k8s_service_account_name = "cert-manager-google-cas-issuer"
}

output "cert_manager_identity" {
  description = "Cert-manager service identity"
  value = {
    name  = module.cert_manager_identity.service_account_name
    email = module.cert_manager_identity.service_account_email
  }
}

module "artifact_storage" {
  source            = "./modules/gcs"
  project           = local.project
  location          = local.region
  bucket_suffix     = "artifacts"
  delete_after_days = 30
  product           = local.product
  environment       = var.environment
  admin_service_accounts = [
    module.service_identity["executor"],
    module.service_identity["driver"],
    module.service_identity["assigner"],
  ]
  viewer_service_accounts = [
    # meter only downloads the metrics bundle from the artifacts bucket
    module.service_identity["meter"],
  ]
  token_creator_accounts = [
    module.service_identity["driver"],
    module.service_identity["assigner"],
  ]
}

output "artifact_storage" {
  description = "Artifact storage"
  value = {
    name = module.artifact_storage.name
    url  = module.artifact_storage.url
  }
}

module "deps_storage" {
  source        = "./modules/gcs"
  project       = local.project
  location      = local.region
  bucket_suffix = "deps"
  product       = local.product
  environment   = var.environment
  admin_service_accounts = [
    module.service_identity["assigner"],
  ]
}

output "deps_storage" {
  description = "Deps storage"
  value = {
    name = module.deps_storage.name
    url  = module.deps_storage.url
  }
}

# Single shared hive/trigger bucket: created only in stgn and read by BOTH stgn and prod agent-hive
# (one simulation.yaml across envs), so prod does not create its own — it reads this stgn-owned bucket.
module "hive_storage" {
  count         = var.environment == "stgn" ? 1 : 0
  source        = "./modules/gcs"
  project       = local.project
  location      = local.region
  bucket_suffix = "hive"
  product       = local.product
  environment   = var.environment
  viewer_service_accounts = [
    module.service_identity["agent-hive"], # stgn agent-hive (bucket owner)
    {                                      # cross-env reader: prod agent-hive reads this shared bucket
      service_account_name  = "ifed-prod-agent-hive"
      service_account_email = "ifed-prod-agent-hive@jetbrains-fed-compute.iam.gserviceaccount.com"
    },
  ]
}

output "hive_storage" {
  description = "Hive storage (stgn-owned, shared with prod)"
  value = var.environment == "stgn" ? {
    name = module.hive_storage[0].name
    url  = module.hive_storage[0].url
  } : null
}

module "load_balancer" {
  source      = "./modules/load-balancer"
  project     = local.project
  region      = local.region
  environment = var.environment
  name        = "load-balancer"
  # NEG name must match the cloud.google.com/neg annotation set by the api-gate
  # Helm chart (api-gate/helm/defaults.yaml + {stgn,prod}/values.yaml). Stgn is
  # grandfathered in on "api-gate-neg"; prod uses an env-scoped name so the two
  # clusters can coexist in the same zone.
  neg_name = var.environment == "prod" ? "api-gate-neg-prod" : "api-gate-neg"
  port     = 8000
  domain   = var.domain_suffix
  network  = module.vpc.vpc_name
}

output "load_balancer" {
  description = "Load balancer"
  value = {
    ip  = module.load_balancer.external_ip
    url = module.load_balancer.https_url
  }
}

module "temporal_database" {
  source             = "./modules/postgres"
  project            = local.project
  region             = local.region
  environment        = var.environment
  instance_prefix    = "temporal"
  tier               = var.temporal_db_tier
  database_names     = ["temporal", "temporal_visibility"]
  iam_users          = [module.service_identity["temporal"].service_account_email]
  iam_user_audit_log = ["write", "ddl", "role"]
  postgres_version   = "POSTGRES_15"
}

output "temporal_database" {
  description = "Temporal database"
  value = {
    connection_name = module.temporal_database.connection_name
    iam_user        = module.service_identity["temporal"].service_account_email
    databases       = module.temporal_database.database_names
  }
}

module "private_ca" {
  source                             = "./modules/private-ca"
  project                            = local.project
  region                             = local.region
  environment                        = var.environment
  name                               = "temporal"
  organization                       = "JetBrains"
  cert_manager_service_account_email = module.cert_manager_identity.service_account_email
  deletion_protection                = var.environment == "prod"
}

output "private_ca" {
  description = "Private CA for Temporal TLS"
  value = {
    ca_pool_name = module.private_ca.ca_pool_name
    ca_pool_id   = module.private_ca.ca_pool_id
  }
}

module "oauth_secret" {
  source = "./modules/oauth-secret"

  project               = local.project
  environment           = var.environment
  product               = local.product
  service_account_email = module.service_identity["oauth-forward"].service_account_email
}

output "oauth_secret" {
  description = "OAuth credentials secret"
  value = {
    secret_id   = module.oauth_secret.secret_id
    secret_name = module.oauth_secret.secret_name
  }
}

# Grafana admin creds for the self-hosted monitoring stack; JSON {user,password} value is managed out-of-band and synced into the k8s grafana-admin secret by monitoring/{env}/upgrade.sh.
resource "google_secret_manager_secret" "grafana_admin" {
  secret_id = "${var.environment}-grafana-admin"
  project   = local.project

  replication {
    auto {}
  }

  labels = {
    environment = var.environment
    service     = "monitoring"
  }
}

resource "google_secret_manager_secret" "grafana_admin_canonical" {
  secret_id = "${local.product}-${var.environment}-grafana-admin"
  project   = local.project

  replication {
    auto {}
  }

  labels = {
    environment = var.environment
    service     = "monitoring"
  }
}

output "grafana_admin_secret" {
  description = "Grafana admin credentials secret (value managed out-of-band)"
  value       = google_secret_manager_secret.grafana_admin_canonical.secret_id
}

module "session_signing_key" {
  source = "./modules/session-signing-key"

  project               = local.project
  environment           = var.environment
  product               = local.product
  service_account_email = module.service_identity["oauth-apikey"].service_account_email
}

output "session_signing_key_secret" {
  description = "ifed session-token signing key secret"
  value = {
    secret_id   = module.session_signing_key.secret_id
    secret_name = module.session_signing_key.secret_name
  }
}

