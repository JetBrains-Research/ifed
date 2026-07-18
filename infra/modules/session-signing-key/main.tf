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

variable "service_account_email" {
  description = "Service account email to grant secret access"
  type        = string
}

# RSA private key that the auth service uses to sign ifed session tokens (/auth/v1/session:*).
# Consumed at deploy time by auth/apikey/*/upgrade.sh (sync_gcp_secret) into a k8s Secret; the value
# itself is populated out-of-band (gcloud secrets versions add) and never stored in terraform state.
resource "google_secret_manager_secret" "session_signing_key" {
  secret_id = "${var.product}-${var.environment}-session-signing-key"
  project   = var.project

  replication {
    auto {}
  }

  labels = {
    environment = var.environment
    service     = "oauth-apikey"
  }
}

resource "google_secret_manager_secret_iam_member" "session_signing_key_accessor" {
  secret_id = google_secret_manager_secret.session_signing_key.id
  role      = "roles/secretmanager.secretAccessor"
  member    = "serviceAccount:${var.service_account_email}"
}

output "secret_id" {
  description = "Secret Manager secret ID"
  value       = google_secret_manager_secret.session_signing_key.secret_id
}

output "secret_name" {
  description = "Secret Manager secret name (full resource name)"
  value       = google_secret_manager_secret.session_signing_key.name
}
