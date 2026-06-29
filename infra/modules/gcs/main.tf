# Google Cloud Storage Bucket module

variable "project" {
  description = "GCP project ID"
  type        = string
}

variable "location" {
  description = "GCS bucket location"
  type        = string
}

variable "bucket_suffix" {
  description = "Suffix of the GCS bucket"
  type        = string
}

variable "delete_after_days" {
  description = "Delete objects older than this many days"
  type        = number
  default     = null
}

variable "product" {
  description = "Product name"
  type        = string
}

variable "environment" {
  description = "Environment name"
  type        = string
}

variable "admin_service_accounts" {
  description = "List of service account objects to grant objectAdmin access"
  type = list(object({
    service_account_name  = string
    service_account_email = string
  }))
  default = []
}

variable "viewer_service_accounts" {
  description = "List of service account objects to grant objectViewer access"
  type = list(object({
    service_account_name  = string
    service_account_email = string
  }))
  default = []
}

variable "token_creator_accounts" {
  description = "List of service account objects to grant tokenCreator role (for signing URLs)"
  type = list(object({
    service_account_name  = string
    service_account_email = string
  }))
  default = []
}

resource "google_storage_bucket" "this" {
  project                     = var.project
  name                        = "${var.product}-${var.environment}-${var.bucket_suffix}"
  location                    = var.location
  storage_class               = "STANDARD"
  uniform_bucket_level_access = true
  public_access_prevention    = "enforced"
  force_destroy               = var.environment != "prod"

  labels = {
    product     = var.product
    environment = var.environment
  }

  dynamic "lifecycle_rule" {
    for_each = var.delete_after_days != null ? [var.delete_after_days] : []
    content {
      action {
        type = "Delete"
      }
      condition {
        age = lifecycle_rule.value
      }
    }
  }
}

resource "google_storage_bucket_iam_member" "object_admin" {
  for_each = { for acc in var.admin_service_accounts : acc.service_account_email => acc }
  bucket   = google_storage_bucket.this.name
  role     = "roles/storage.objectAdmin"
  member   = "serviceAccount:${each.value.service_account_email}"
}

resource "google_storage_bucket_iam_member" "object_viewer" {
  for_each = { for acc in var.viewer_service_accounts : acc.service_account_email => acc }
  bucket   = google_storage_bucket.this.name
  role     = "roles/storage.objectViewer"
  member   = "serviceAccount:${each.value.service_account_email}"
}

resource "google_service_account_iam_member" "token_creator" {
  for_each           = { for acc in var.token_creator_accounts : acc.service_account_email => acc }
  service_account_id = each.value.service_account_name
  role               = "roles/iam.serviceAccountTokenCreator"
  member             = "serviceAccount:${each.value.service_account_email}"
}

output "name" {
  description = "Bucket name"
  value       = google_storage_bucket.this.name
}

output "url" {
  description = "Bucket URL"
  value       = google_storage_bucket.this.url
}

output "self_link" {
  description = "Bucket self link"
  value       = google_storage_bucket.this.self_link
}
