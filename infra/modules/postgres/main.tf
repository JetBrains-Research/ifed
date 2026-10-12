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

variable "database_names" {
  description = "List of database names to create"
  type        = list(string)
}

variable "iam_users" {
  description = "List of service account emails to grant IAM database access"
  type        = list(string)
}

variable "iam_user_audit_log" {
  description = "pgAudit statement classes for application IAM roles; other roles retain the instance policy"
  type        = list(string)
  default     = ["all"]

  validation {
    condition = length(var.iam_user_audit_log) > 0 && alltrue([
      for class in var.iam_user_audit_log : contains(["all", "read", "write", "function", "role", "ddl", "misc", "misc_set"], class)
    ])
    error_message = "Provide at least one supported pgAudit statement class."
  }
}

variable "postgres_version" {
  description = "PostgreSQL version"
  type        = string
}

locals {
  iam_usernames  = [for email in var.iam_users : trimsuffix(email, ".gserviceaccount.com")]
  grant_job_name = "db-grants-${var.instance_prefix}-${var.environment}"
}

resource "google_sql_database_instance" "this" {
  name                = "${var.environment}-${var.instance_prefix}"
  project             = var.project
  region              = var.region
  database_version    = var.postgres_version
  deletion_protection = var.environment == "prod"

  settings {
    tier                  = var.tier
    availability_type     = var.environment == "prod" ? "REGIONAL" : "ZONAL"
    edition               = "ENTERPRISE"
    connector_enforcement = "REQUIRED"

    database_flags {
      name  = "cloudsql.iam_authentication"
      value = "on"
    }

    database_flags {
      name  = "cloudsql.enable_pgaudit"
      value = "on"
    }
    database_flags {
      name  = "pgaudit.log"
      value = "all"
    }

    ip_configuration {
      ipv4_enabled = true
      ssl_mode     = "ENCRYPTED_ONLY"
    }

    backup_configuration {
      enabled            = var.environment == "prod"
      start_time         = "03:00"
      binary_log_enabled = false
    }

    password_validation_policy {
      enable_password_policy      = true
      min_length                  = 8
      complexity                  = "COMPLEXITY_DEFAULT"
      reuse_interval              = 5
      disallow_username_substring = true
      password_change_interval    = "0s"
    }

    user_labels = {
      environment = var.environment
      service     = var.instance_prefix
    }
  }
}

resource "google_sql_database" "this" {
  for_each = toset(var.database_names)

  name     = each.value
  instance = google_sql_database_instance.this.name
  project  = var.project

  # ABANDON: Don't delete database directly - instance deletion will cascade
  # This avoids ownership issues when IAM users own objects in the database
  deletion_policy = "ABANDON"
}

# Generate random password for postgres admin user
resource "random_password" "postgres" {
  length  = 24
  special = true
}

# Set password for the default postgres user
resource "google_sql_user" "postgres" {
  name     = "postgres"
  instance = google_sql_database_instance.this.name
  project  = var.project
  password = random_password.postgres.result

  # ABANDON: Don't delete postgres user - instance deletion will handle it
  deletion_policy = "ABANDON"
}

# Store password in Secret Manager
resource "google_secret_manager_secret" "postgres_password" {
  secret_id = "${var.environment}-${var.instance_prefix}-postgres-password"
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

resource "google_secret_manager_secret" "postgres_password_canonical" {
  secret_id = "ifed-${var.environment}-${var.instance_prefix}-postgres-password"
  project   = var.project

  replication {
    auto {}
  }

  labels = {
    environment = var.environment
    service     = var.instance_prefix
  }
}

resource "google_secret_manager_secret_version" "postgres_password_canonical" {
  secret      = google_secret_manager_secret.postgres_password_canonical.id
  secret_data = random_password.postgres.result
}

# Wait for IAM authentication to be fully initialized
# The cloudsqliamserviceaccount role is created asynchronously
resource "time_sleep" "wait_for_iam_auth" {
  depends_on      = [google_sql_database.this, google_sql_user.postgres]
  create_duration = "30s" // todo: rework this place -- no timeout
}

# IAM database users (service accounts)
resource "google_sql_user" "iam_users" {
  for_each = toset(var.iam_users)

  name     = trimsuffix(each.value, ".gserviceaccount.com")
  instance = google_sql_database_instance.this.name
  project  = var.project
  type     = "CLOUD_IAM_SERVICE_ACCOUNT"

  # ABANDON: Don't delete user directly - instance deletion will cascade
  # This avoids "role cannot be dropped because some objects depend on it" errors
  deletion_policy = "ABANDON"

  depends_on = [time_sleep.wait_for_iam_auth]
}

resource "google_service_account" "grant_job" {
  account_id   = "db-grant-${var.instance_prefix}-${var.environment}"
  display_name = "DB grants job for ${var.instance_prefix} (${var.environment})"
  project      = var.project
}

resource "google_project_iam_member" "grant_job_cloudsql_client" {
  project = var.project
  role    = "roles/cloudsql.client"
  member  = "serviceAccount:${google_service_account.grant_job.email}"
}

resource "google_project_iam_member" "grant_job_run_admin" {
  project = var.project
  role    = "roles/run.admin"
  member  = "serviceAccount:${google_service_account.grant_job.email}"
}

resource "google_secret_manager_secret_iam_member" "grant_job_secret_accessor" {
  secret_id = google_secret_manager_secret.postgres_password_canonical.id
  role      = "roles/secretmanager.secretAccessor"
  member    = "serviceAccount:${google_service_account.grant_job.email}"
}

resource "random_id" "grant_job_execution" {
  byte_length = 4

  keepers = {
    iam_users = join(",", local.iam_usernames)
    databases = join(",", var.database_names)
    audit_log = join(",", var.iam_user_audit_log)
  }
}

resource "google_cloud_run_v2_job" "grant_db_permissions" {
  provider            = google-beta
  name                = local.grant_job_name
  location            = var.region
  project             = var.project
  deletion_protection = false
  run_execution_token = random_id.grant_job_execution.hex

  template {
    parallelism = 1
    task_count  = 1

    template {
      service_account = google_service_account.grant_job.email

      volumes {
        name = "cloudsql"
        cloud_sql_instance {
          instances = [google_sql_database_instance.this.connection_name]
        }
      }

      containers {
        image   = "gcr.io/google.com/cloudsdktool/cloud-sdk:slim"
        command = ["bash", "-c"]
        args = [<<-EOT
          set -euo pipefail
          apt-get update -y
          apt-get install -y --no-install-recommends postgresql-client
          export PGPASSWORD="$${POSTGRES_PASSWORD}"

          IFS=',' read -r -a DBS <<< "$${DATABASES}"
          IFS=',' read -r -a USERS <<< "$${IAM_USERS}"

          for db in "$${DBS[@]}"; do
            for user in "$${USERS[@]}"; do
              psql "host=/cloudsql/$${CONNECTION_NAME} user=postgres dbname=$${db} sslmode=disable" -v ON_ERROR_STOP=1 -v iam_user="$${user}" -v database="$${db}" -v audit_log="$${IAM_USER_AUDIT_LOG}" <<'SQL'
                GRANT ALL PRIVILEGES ON SCHEMA public TO :"iam_user";
                GRANT CREATE ON DATABASE :"database" TO :"iam_user";
                ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLES TO :"iam_user";
                ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT USAGE, SELECT, UPDATE ON SEQUENCES TO :"iam_user";
                ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT EXECUTE ON FUNCTIONS TO :"iam_user";
                CREATE EXTENSION IF NOT EXISTS pgaudit;
                ALTER ROLE :"iam_user" SET pgaudit.log = :'audit_log';
SQL
            done
          done

        EOT
        ]

        env {
          name  = "CONNECTION_NAME"
          value = google_sql_database_instance.this.connection_name
        }

        env {
          name  = "DATABASES"
          value = join(",", var.database_names)
        }

        env {
          name  = "IAM_USERS"
          value = join(",", local.iam_usernames)
        }

        env {
          name  = "IAM_USER_AUDIT_LOG"
          value = join(",", var.iam_user_audit_log)
        }

        env {
          name = "POSTGRES_PASSWORD"
          value_source {
            secret_key_ref {
              secret  = google_secret_manager_secret.postgres_password_canonical.secret_id
              version = "latest"
            }
          }
        }

        volume_mounts {
          name       = "cloudsql"
          mount_path = "/cloudsql"
        }
      }
    }
  }

  depends_on = [
    google_project_iam_member.grant_job_cloudsql_client,
    google_project_iam_member.grant_job_run_admin,
    google_secret_manager_secret_iam_member.grant_job_secret_accessor,
    google_sql_user.postgres,
    google_sql_user.iam_users,
    google_sql_database.this
  ]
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

resource "google_project_iam_audit_config" "cloudsql_audit" {
  project = var.project
  service = "cloudsql.googleapis.com"

  audit_log_config {
    log_type = "ADMIN_READ"
  }
  audit_log_config {
    log_type = "DATA_READ"
  }
  audit_log_config {
    log_type = "DATA_WRITE"
  }
}

output "connection_name" {
  description = "Cloud SQL instance connection name for the Auth Proxy"
  value       = google_sql_database_instance.this.connection_name
}

output "instance_name" {
  description = "Cloud SQL instance name"
  value       = google_sql_database_instance.this.name
}

output "database_names" {
  description = "Database names"
  value       = [for db in google_sql_database.this : db.name]
}

output "instance_ip" {
  description = "Public IP address of the instance"
  value       = google_sql_database_instance.this.public_ip_address
}

output "postgres_password_secret" {
  description = "Secret Manager secret name containing the postgres password"
  value       = google_secret_manager_secret.postgres_password_canonical.secret_id
}
