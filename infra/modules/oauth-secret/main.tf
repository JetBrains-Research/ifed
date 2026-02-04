variable "project" {
  description = "GCP project ID"
  type        = string
}

variable "environment" {
  description = "Environment name (stgn, prod)"
  type        = string
}

variable "product" {
  description = "Product name"
  type        = string
}

variable "oauth_client_id" {
  description = "Google OAuth client ID"
  type        = string
  sensitive   = true
}

variable "oauth_client_secret" {
  description = "Google OAuth client secret"
  type        = string
  sensitive   = true
}

variable "allowed_email_domain" {
  description = "Email domain allowed to authenticate"
  type        = string
}

variable "cookie_secret" {
  description = "Cookie secret for traefik-forward-auth"
  type        = string
  sensitive   = true
}

variable "service_account_email" {
  description = "Service account email to grant secret access"
  type        = string
}

resource "google_secret_manager_secret" "oauth_credentials" {
  secret_id = "${var.product}-${var.environment}-oauth-credentials"
  project   = var.project

  replication {
    auto {}
  }

  labels = {
    environment = var.environment
    service     = "oauth-forward"
  }
}

resource "google_secret_manager_secret_version" "oauth_credentials" {
  secret = google_secret_manager_secret.oauth_credentials.id
  secret_data = jsonencode({
    client_id            = var.oauth_client_id
    client_secret        = var.oauth_client_secret
    allowed_email_domain = var.allowed_email_domain
    cookie_secret        = var.cookie_secret
  })
}

resource "google_secret_manager_secret_iam_member" "oauth_secret_accessor" {
  secret_id = google_secret_manager_secret.oauth_credentials.id
  role      = "roles/secretmanager.secretAccessor"
  member    = "serviceAccount:${var.service_account_email}"
}

output "secret_id" {
  description = "Secret Manager secret ID"
  value       = google_secret_manager_secret.oauth_credentials.secret_id
}

output "secret_name" {
  description = "Secret Manager secret name (full resource name)"
  value       = google_secret_manager_secret.oauth_credentials.name
}
