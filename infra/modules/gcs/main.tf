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
}

variable "product" {
  description = "Product name"
  type        = string
}

variable "environment" {
  description = "Environment name"
  type        = string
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

  lifecycle_rule {
    action {
      type = "Delete"
    }
    condition {
      age = var.delete_after_days
    }
  }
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
