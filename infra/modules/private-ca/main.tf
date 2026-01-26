variable "project" {
  description = "GCP project ID"
  type        = string
}

variable "region" {
  description = "GCP region"
  type        = string
}

variable "environment" {
  description = "Environment name (stgn, prod)"
  type        = string
}

variable "name" {
  description = "Name for the CA pool and certificate authority"
  type        = string
}

variable "organization" {
  description = "Organization name for the CA certificate subject"
  type        = string
}

variable "ca_lifetime" {
  description = "CA certificate lifetime in seconds"
  type        = string
  default     = "315360000s"
}

variable "cert_manager_service_account_email" {
  description = "Email of the cert-manager GCP service account"
  type        = string
}

variable "deletion_protection" {
  description = "Enable deletion protection for the CA (recommended true for production)"
  type        = bool
  default     = true
}

resource "google_project_service" "ca_api" {
  project = var.project
  service = "privateca.googleapis.com"

  disable_on_destroy = false
}

resource "google_privateca_ca_pool" "this" {
  name     = "${var.name}-${var.environment}"
  location = var.region
  project  = var.project
  tier     = "DEVOPS"

  depends_on = [google_project_service.ca_api]
}

resource "google_privateca_certificate_authority" "this" {
  pool                     = google_privateca_ca_pool.this.name
  certificate_authority_id = "${var.name}-ca"
  location                 = var.region
  project                  = var.project
  lifetime                 = var.ca_lifetime
  type                     = "SELF_SIGNED"

  config {
    subject_config {
      subject {
        organization = var.organization
        common_name  = "${var.name} CA ${var.environment}"
      }
    }
    x509_config {
      ca_options {
        is_ca = true
      }
      key_usage {
        base_key_usage {
          cert_sign = true
          crl_sign  = true
        }
        extended_key_usage {
          server_auth = true
          client_auth = true
        }
      }
    }
  }

  key_spec {
    algorithm = "EC_P256_SHA256"
  }

  deletion_protection = var.deletion_protection

  depends_on = [google_privateca_ca_pool.this]
}

resource "google_privateca_ca_pool_iam_member" "cert_manager" {
  ca_pool  = google_privateca_ca_pool.this.id
  location = var.region
  role     = "roles/privateca.certificateRequester"
  member   = "serviceAccount:${var.cert_manager_service_account_email}"
}

output "ca_pool_id" {
  description = "ID of the CA pool"
  value       = google_privateca_ca_pool.this.id
}

output "ca_pool_name" {
  description = "Name of the CA pool"
  value       = google_privateca_ca_pool.this.name
}

output "certificate_authority_id" {
  description = "ID of the certificate authority"
  value       = google_privateca_certificate_authority.this.id
}
