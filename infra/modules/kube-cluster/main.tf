variable "name" {
  description = "Name of the GKE cluster"
  type        = string
}

variable "location" {
  description = "Location for the GKE cluster (zone or region)"
  type        = string
}

variable "project" {
  description = "GCP project ID"
  type        = string
}

variable "node_count" {
  description = "Initial node count; subsequent capacity is owned by the autoscaler"
  type        = number
}

variable "autoscaling" {
  description = "Minimum and maximum node count per zone"
  type = object({
    min_node_count = number
    max_node_count = number
  })

  validation {
    condition = (
      var.autoscaling.min_node_count >= 1 &&
      var.autoscaling.max_node_count >= var.autoscaling.min_node_count &&
      floor(var.autoscaling.min_node_count) == var.autoscaling.min_node_count &&
      floor(var.autoscaling.max_node_count) == var.autoscaling.max_node_count
    )
    error_message = "Node counts must be positive integers, with maximum at least minimum."
  }
}

variable "machine_type" {
  description = "Machine type for nodes"
  type        = string
}

variable "disk_size_gb" {
  description = "Disk size in GB for nodes"
  type        = number
}

variable "network" {
  description = "VPC network name"
  type        = string
}

variable "subnetwork" {
  description = "VPC subnetwork name"
  type        = string
}

variable "pods_range_name" {
  description = "Name of the secondary IP range for pods"
  type        = string
}

variable "services_range_name" {
  description = "Name of the secondary IP range for services"
  type        = string
}

variable "environment" {
  description = "Name of environment: stgn or prod"
  type        = string
}

variable "master_authorized_networks" {
  description = "List of authorized networks for master API access"
  type = list(object({
    cidr_block   = string
    display_name = string
  }))
}

variable "master_ipv4_cidr_block" {
  description = "CIDR block for the master nodes"
  type        = string
}

variable "enable_binary_auth" {
  description = "Enable Binary Authorization with REQUIRE_ATTESTATION (requires an attestor to be configured)"
  type        = bool
  default     = false
}

resource "google_container_cluster" "this" {
  name                     = var.name
  location                 = var.location
  initial_node_count       = 1
  remove_default_node_pool = true
  deletion_protection      = var.environment == "prod"
  network                  = var.network
  subnetwork               = var.subnetwork

  ip_allocation_policy {
    cluster_secondary_range_name  = var.pods_range_name
    services_secondary_range_name = var.services_range_name
  }

  workload_identity_config {
    workload_pool = "${var.project}.svc.id.goog"
  }

  private_cluster_config {
    enable_private_nodes    = true
    enable_private_endpoint = false
    master_ipv4_cidr_block  = var.master_ipv4_cidr_block
  }

  master_authorized_networks_config {
    dynamic "cidr_blocks" {
      for_each = var.master_authorized_networks
      content {
        cidr_block   = cidr_blocks.value.cidr_block
        display_name = cidr_blocks.value.display_name
      }
    }
  }

  binary_authorization {
    evaluation_mode = var.enable_binary_auth ? "REQUIRE_ATTESTATION" : "PROJECT_SINGLETON_POLICY_ENFORCE"
  }

  datapath_provider = "ADVANCED_DATAPATH"

  security_posture_config {
    mode               = "BASIC"
    vulnerability_mode = "VULNERABILITY_BASIC"
  }

  cluster_autoscaling {
    enabled = false
  }

  maintenance_policy {
    recurring_window {
      start_time = "2026-01-01T04:00:00Z"
      end_time   = "2026-01-01T12:00:00Z"
      recurrence = "FREQ=WEEKLY;BYDAY=SA,SU"
    }
  }
}

resource "google_container_node_pool" "this" {
  name       = "default-pool"
  cluster    = google_container_cluster.this.name
  location   = google_container_cluster.this.location
  node_count = var.node_count

  autoscaling {
    min_node_count = var.autoscaling.min_node_count
    max_node_count = var.autoscaling.max_node_count
  }

  lifecycle {
    ignore_changes = [node_count]
  }

  node_config {
    machine_type = var.machine_type
    disk_size_gb = var.disk_size_gb
    disk_type    = "pd-ssd"
    workload_metadata_config {
      mode = "GKE_METADATA"
    }

    shielded_instance_config {
      enable_secure_boot          = true
      enable_integrity_monitoring = true
    }

    image_type = "COS_CONTAINERD"
    metadata = {
      disable-legacy-endpoints = "true"
    }

    labels = {
      cluster     = var.name
      environment = var.environment
    }

    tags = ["gke-${var.name}"]
  }

  management {
    auto_repair  = true
    auto_upgrade = true
  }
}

output "endpoint" { value = google_container_cluster.this.endpoint }
output "ca_certificate" { value = google_container_cluster.this.master_auth[0].cluster_ca_certificate }
output "workload_identity_pool" { value = "${var.project}.svc.id.goog" }
output "name" { value = google_container_cluster.this.name }
output "location" { value = google_container_cluster.this.location }
