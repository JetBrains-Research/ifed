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
  services                    = ["assigner", "driver", "executor", "api-gate"]
}

provider "google" {
  project = local.project
  region  = local.region
}

module "artifact_registry" {
  source        = "../modules/terraform/artifact-registry"
  project       = local.project
  location      = local.region
  repository_id = local.product
}

module "vpc" {
  source              = "../modules/terraform/vpc"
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

# GKE Cluster with VPC configuration
module "kube_cluster" {
  source                     = "../modules/terraform/kube-cluster"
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

  source       = "../modules/terraform/workload-identity"
  project      = local.project
  product      = local.product
  environment  = var.environment
  service_name = each.key
}

/*module "assigner_load_balancer" {
  source      = "../modules/terraform/load-balancer"
  project     = local.project
  region      = local.region
  environment = var.environment
  name        = "assigner-load-balancer"
  neg_name    = "assigner-load-balancer-neg"
  port        = 8000
  domain      = "assigner.${var.domain_suffix}"
  network     = module.vpc.vpc_name
}

module "driver_load_balancer" {
  source      = "../modules/terraform/load-balancer"
  project     = local.project
  region      = local.region
  environment = var.environment
  name        = "driver-load-balancer"
  neg_name    = "driver-load-balancer"
  port        = 8000
  domain      = "driver.${var.domain_suffix}"
  network     = module.vpc.vpc_name
}

output "assigner_load_balancer_ip" {
  description = "External IP address of the assigner load balancer"
  value       = module.assigner_load_balancer.external_ip
}

output "assigner_load_balancer_url" {
  description = "HTTPS URL of the assigner load balancer"
  value       = module.assigner_load_balancer.https_url
}

output "driver_load_balancer_ip" {
  description = "External IP address of the driver load balancer"
  value       = module.driver_load_balancer.external_ip
}

output "driver_load_balancer_url" {
  description = "HTTPS URL of the driver load balancer"
  value       = module.driver_load_balancer.https_url
}
*/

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
