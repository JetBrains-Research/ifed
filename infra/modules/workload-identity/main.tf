variable "project" {
  description = "GCP project ID"
  type        = string
}

variable "environment" {
  description = "Environment name (stgn, prod)"
  type        = string
}

variable "namespace" {
  description = "Kubernetes namespace"
  type        = string
  default     = "default"
}

variable "service_name" {
  description = "Service name (used for GCP service account naming)"
  type        = string
}

variable "k8s_service_account_name" {
  description = "Kubernetes service account name (defaults to service_name)"
  type        = string
  default     = null
}

variable "product" {
  description = "System name"
  type        = string
}

resource "google_service_account" "workload" {
  account_id   = "${var.product}-${var.environment}-${var.service_name}"
  display_name = "${var.product} ${var.environment} ${var.service_name}"
  project      = var.project
}

resource "google_service_account_iam_member" "workload_identity_binding" {
  service_account_id = google_service_account.workload.name
  role               = "roles/iam.workloadIdentityUser"
  member             = "serviceAccount:${var.project}.svc.id.goog[${var.namespace}/${coalesce(var.k8s_service_account_name, var.service_name)}]"
}

output "service_account_email" {
  description = "Email of the GCP service account"
  value       = google_service_account.workload.email
}

output "service_account_name" {
  description = "Full resource name of the GCP service account"
  value       = google_service_account.workload.name
}
