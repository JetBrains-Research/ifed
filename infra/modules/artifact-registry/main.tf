# Google Artifact Registry Repository module

variable "project" {
  description = "GCP project ID"
  type        = string
}

variable "location" {
  description = "GCP region for the repository"
  type        = string
}

variable "repository_id" {
  description = "Repository ID"
  type        = string
}

variable "format" {
  description = "Repository format (DOCKER, MAVEN, NPM, etc.)"
  type        = string
  default     = "DOCKER"
}

variable "description" {
  description = "Repository description"
  type        = string
  default     = ""
}

variable "labels" {
  description = "Labels to apply to the repository"
  type        = map(string)
  default     = {}
}

variable "cleanup_policy_dry_run" {
  description = "If true, cleanup policies will be in dry run mode"
  type        = bool
  default     = false
}

resource "google_artifact_registry_repository" "this" {
  project       = var.project
  location      = var.location
  repository_id = var.repository_id
  format        = var.format
  description   = var.description
  labels        = var.labels

  cleanup_policies {
    id     = "keep-recent"
    action = "KEEP"
    most_recent_versions {
      keep_count = 10
    }
  }

  cleanup_policies {
    id     = "delete-old-untagged"
    action = "DELETE"
    condition {
      tag_state  = "UNTAGGED"
      older_than = "604800s" # 7 days in seconds
    }
  }

  cleanup_policy_dry_run = var.cleanup_policy_dry_run
}

output "id" {
  description = "Repository ID"
  value       = google_artifact_registry_repository.this.id
}

output "name" {
  description = "Repository name"
  value       = google_artifact_registry_repository.this.name
}

output "repository_url" {
  description = "Repository URL for docker/artifact access"
  value       = "${var.location}-docker.pkg.dev/${var.project}/${var.repository_id}"
}
