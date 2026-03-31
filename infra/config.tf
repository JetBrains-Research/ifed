variable "environment" {
  type = string
}

variable "kube_node_count" {
  type = number
}

variable "kube_machine_type" {
  type = string
}

variable "kube_disk_size_gb" {
  type = number
}

variable "domain_suffix" {
  type = string
}

variable "kube_zone" {
  type = string
}

variable "master_authorized_networks" {
  description = "List of authorized networks for GKE master API access"
  type = list(object({
    cidr_block   = string
    display_name = string
  }))
}

variable "temporal_db_tier" {
  description = "Cloud SQL tier for Temporal database"
  type        = string
}

