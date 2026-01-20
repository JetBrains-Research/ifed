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

variable "instance_prefix" {
  description = "PostgreSQL instance name suffix"
  type        = string
}

variable "tier" {
  description = "Machine tier (e.g., db-f1-micro, db-g1-small, db-custom-1-3840)"
  type        = string
}

variable "database_name" {
  description = "Name of the database to create"
  type        = string
}

variable "iam_users" {
  description = "List of service account emails to grant IAM database access"
  type        = list(string)
}

variable "postgres_version" {
  description = "PostgreSQL version"
  type        = string
  default     = "POSTGRES_15"
}

resource "google_sql_database_instance" "this" {
  name                = "${var.project}-${var.environment}-${var.instance_prefix}"
  project             = var.project
  region              = var.region
  database_version    = var.postgres_version
  deletion_protection = var.environment == "prod"

  settings {
    tier              = var.tier
    availability_type = var.environment == "prod" ? "REGIONAL" : "ZONAL"
    edition           = "ENTERPRISE"

    database_flags {
      name  = "cloudsql.iam_authentication"
      value = "on"
    }

    ip_configuration {
      ipv4_enabled = true
      # Cloud SQL Auth Proxy handles secure connection
      # No need for private IP in staging
    }

    backup_configuration {
      enabled            = var.environment == "prod"
      start_time         = "03:00"
      binary_log_enabled = false
    }

    user_labels = {
      environment = var.environment
      service     = var.instance_prefix
    }
  }
}

resource "google_sql_database" "this" {
  name     = var.database_name
  instance = google_sql_database_instance.this.name
  project  = var.project
}

# Generate random password for postgres admin user
resource "random_password" "postgres" {
  length  = 24
  special = false
}

# Set password for the default postgres user
resource "google_sql_user" "postgres" {
  name     = "postgres"
  instance = google_sql_database_instance.this.name
  project  = var.project
  password = random_password.postgres.result
}

# Store password in Secret Manager
resource "google_secret_manager_secret" "postgres_password" {
  secret_id = "${var.project}-${var.environment}-${var.instance_prefix}-postgres-password"
  project   = var.project

  replication {
    auto {}
  }

  labels = {
    environment = var.environment
    service     = var.instance_prefix
  }
}

resource "google_secret_manager_secret_version" "postgres_password" {
  secret      = google_secret_manager_secret.postgres_password.id
  secret_data = random_password.postgres.result
}

# Wait for IAM authentication to be fully initialized
# The cloudsqliamserviceaccount role is created asynchronously
resource "time_sleep" "wait_for_iam_auth" {
  depends_on      = [google_sql_database.this]
  create_duration = "30s"
}

# IAM database users (service accounts)
resource "google_sql_user" "iam_users" {
  for_each = toset(var.iam_users)

  name     = trimsuffix(each.value, ".gserviceaccount.com")
  instance = google_sql_database_instance.this.name
  project  = var.project
  type     = "CLOUD_IAM_SERVICE_ACCOUNT"

  depends_on = [time_sleep.wait_for_iam_auth]
}

# Grant Cloud SQL Client role to service accounts (for proxy connection)
resource "google_project_iam_member" "cloudsql_client" {
  for_each = toset(var.iam_users)

  project = var.project
  role    = "roles/cloudsql.client"
  member  = "serviceAccount:${each.value}"
}

# Grant Cloud SQL Instance User role (required for IAM authentication)
resource "google_project_iam_member" "cloudsql_instance_user" {
  for_each = toset(var.iam_users)

  project = var.project
  role    = "roles/cloudsql.instanceUser"
  member  = "serviceAccount:${each.value}"
}

output "connection_name" {
  description = "Cloud SQL instance connection name for the Auth Proxy"
  value       = google_sql_database_instance.this.connection_name
}

output "instance_name" {
  description = "Cloud SQL instance name"
  value       = google_sql_database_instance.this.name
}

output "database_name" {
  description = "Database name"
  value       = google_sql_database.this.name
}

output "instance_ip" {
  description = "Public IP address of the instance"
  value       = google_sql_database_instance.this.public_ip_address
}

output "postgres_password_secret" {
  description = "Secret Manager secret name containing the postgres password"
  value       = google_secret_manager_secret.postgres_password.secret_id
}
