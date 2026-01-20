terraform {
  required_version = ">= 1.0.0"
  required_providers {
    google = { source = "hashicorp/google", version = "7.15.0" }
    time   = { source = "hashicorp/time", version = "0.12.1" }
    random = { source = "hashicorp/random", version = "3.6.3" }
    null   = { source = "hashicorp/null", version = "3.2.3" }
  }
  backend "gcs" {
    bucket = "ifed-tfstate"
    # prefix provided via -backend-config
  }
}

locals {
  project                     = "jetbrains-fed-compute"
  region                      = "europe-west4"
  product                     = "ifed"
  kube_subnet_cidr            = "10.0.0.0/20"
  kube_pods_cidr              = "10.4.0.0/14"
  kube_services_cidr          = "10.8.0.0/20"
  kube_pods_range_name        = "pods"
  kube_services_range_name    = "services"
  kube_master_ipv4_cidr_block = "172.16.0.0/28"
  // services                    = ["assigner", "driver", "executor", "api-gate", "temporal", "cert-manager"]
  services = ["assigner", "driver", "executor", "api-gate", "temporal"]
}

provider "google" {
  project = local.project
  region  = local.region
}

module "artifact_registry" {
  source        = "./modules/artifact-registry"
  project       = local.project
  location      = local.region
  repository_id = local.product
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

module "kube_cluster" {
  source                     = "./modules/kube-cluster"
  name                       = "${local.product}-${var.environment}"
  location                   = var.kube_zone
  project                    = local.project
  node_count                 = var.kube_node_count
  machine_type               = var.kube_machine_type
  disk_size_gb               = var.kube_disk_size_gb
  network                    = module.vpc.vpc_name
  subnetwork                 = module.vpc.subnet_name
  environment                = var.environment
  pods_range_name            = module.vpc.pods_range_name
  services_range_name        = module.vpc.services_range_name
  master_authorized_networks = var.master_authorized_networks
  master_ipv4_cidr_block     = local.kube_master_ipv4_cidr_block
}

module "service_identity" {
  for_each = toset(local.services)

  source       = "./modules/workload-identity"
  project      = local.project
  product      = local.product
  environment  = var.environment
  service_name = each.key
}

module "artifact_storage" {
  source            = "./modules/gcs"
  project           = local.project
  location          = local.region
  bucket_suffix     = "artifacts"
  delete_after_days = 30
  product           = local.product
  environment       = var.environment
}

module "load_balancer" {
  source      = "./modules/load-balancer"
  project     = local.project
  region      = local.region
  environment = var.environment
  name        = "load-balancer"
  neg_name    = "api-gate-neg"
  port        = 8000
  domain      = var.domain_suffix
  network     = module.vpc.vpc_name
}

module "temporal_database" {
  source          = "./modules/postgres"
  project         = local.project
  region          = local.region
  environment     = var.environment
  instance_prefix = "temporal"
  tier            = var.temporal_db_tier
  database_name   = "temporal"
  iam_users       = [module.service_identity["temporal"].service_account_email]
}

/*resource "google_project_iam_member" "cert_manager_dns_admin" {
  project = local.project
  role    = "roles/dns.admin"
  member  = "serviceAccount:${module.service_identity["cert_manager"].service_account_email}"
}

module "certificate_authority_service" {
  source                = "./modules/gcp-cas"
  project               = local.project
  region                = local.region
  environment           = var.environment
  product               = local.product
  cert_manager_sa_email = module.service_identity["cert_manager"].service_account_email
}*/

output "load_balancer_ip" {
  description = "External IP address of the load balancer"
  value       = module.load_balancer.external_ip
}

output "load_balancer_url" {
  description = "HTTPS URL of the load balancer"
  value       = module.load_balancer.https_url
}

output "vpc_name" {
  value = module.vpc.vpc_name
}

output "subnet_name" {
  value = module.vpc.subnet_name
}

output "kube_cluster_name" {
  value = module.kube_cluster.name
}

output "kube_cluster_location" {
  value = module.kube_cluster.location
}

output "artifact_storage_bucket_name" {
  description = "Name of the artifact storage bucket"
  value       = module.artifact_storage.name
}

output "artifact_storage_url" {
  description = "URL of the artifact storage bucket"
  value       = module.artifact_storage.url
}

output "temporal_db_connection_name" {
  description = "Temporal Cloud SQL instance connection name"
  value       = module.temporal_database.connection_name
}

output "temporal_db_name" {
  description = "Temporal database name"
  value       = module.temporal_database.database_name
}

/*output "cert_manager_service_account_email" {
  description = "Email of the cert-manager service account"
  value       = module.certificate_manager.service_account_email
}

output "gcp_cas_pool_id" {
  description = "Full resource ID of the GCP CAS pool"
  value       = module.certificate_authority_service.ca_pool_id
}

output "gcp_cas_root_ca_name" {
  description = "Full resource name of the GCP CAS root CA"
  value       = module.certificate_authority_service.root_ca_name
}*/
