terraform {
  backend "gcs" {
    bucket = "ifed-tfstate"
    prefix = "cd"
  }
  required_providers {
    google = { source = "hashicorp/google", version = "7.15.0" }
  }
}
variable "project" {
  type    = string
  default = "jetbrains-fed-compute"
}
variable "repository" {
  type    = string
  default = "JetBrains-Research/ifed"
}
provider "google" {
  project = var.project
}
data "google_project" "project" {
  project_id = var.project
}
locals {
  stages = { staging = "stgn", production = "prod", artifacts = "publish" }
  secrets = toset(flatten([for stage, env in local.stages : stage == "artifacts" ? [] : [
    for component in ["temporal-postgres-password", "grafana-admin", "session-signing-key", "oauth-credentials"] : "${stage}/${component}"
  ]]))
}
resource "google_iam_workload_identity_pool" "cd" {
  workload_identity_pool_id = "ifed-cd"
}
resource "google_service_account" "cd" {
  for_each   = local.stages
  account_id = "ifed-cd-${each.value}"
}
resource "google_iam_workload_identity_pool_provider" "github" {
  for_each                           = local.stages
  workload_identity_pool_id          = google_iam_workload_identity_pool.cd.workload_identity_pool_id
  workload_identity_pool_provider_id = each.key
  attribute_mapping = {
    "google.subject"       = "assertion.sub"
    "attribute.repository" = "assertion.repository"
  }
  attribute_condition = "assertion.repository == '${var.repository}' && assertion.ref == 'refs/heads/main' && assertion.sub == 'repo:${var.repository}:environment:${each.key}'"
  oidc { issuer_uri = "https://token.actions.githubusercontent.com" }
}
resource "google_service_account_iam_member" "github" {
  for_each           = local.stages
  service_account_id = google_service_account.cd[each.key].name
  role               = "roles/iam.workloadIdentityUser"
  member             = "principal://iam.googleapis.com/${google_iam_workload_identity_pool.cd.name}/subject/repo:${var.repository}:environment:${each.key}"
}
resource "google_project_iam_member" "cluster_metadata" {
  for_each = toset(["staging", "production"])
  project  = var.project
  role     = "roles/container.clusterViewer"
  member   = "serviceAccount:${google_service_account.cd[each.key].email}"
}
resource "google_artifact_registry_repository_iam_member" "images" {
  project    = var.project
  location   = "europe-west4"
  repository = "ifed"
  role       = "roles/artifactregistry.writer"
  member     = "serviceAccount:${google_service_account.cd["artifacts"].email}"
}
resource "google_artifact_registry_repository_iam_member" "image_readers" {
  for_each   = toset(["staging", "production"])
  project    = var.project
  location   = "europe-west4"
  repository = "ifed"
  role       = "roles/artifactregistry.reader"
  member     = "serviceAccount:${google_service_account.cd[each.key].email}"
}
resource "google_storage_bucket_iam_member" "candidate_writer" {
  bucket = "ifed-stgn-deps"
  role   = "roles/storage.objectAdmin"
  member = "serviceAccount:${google_service_account.cd["artifacts"].email}"
}
resource "google_storage_bucket_iam_member" "promotion_reader" {
  bucket = "ifed-stgn-deps"
  role   = "roles/storage.objectViewer"
  member = "serviceAccount:${google_service_account.cd["production"].email}"
}
resource "google_storage_bucket_iam_member" "promotion_writer" {
  bucket = "ifed-prod-deps"
  role   = "roles/storage.objectAdmin"
  member = "serviceAccount:${google_service_account.cd["production"].email}"
}
resource "google_secret_manager_secret_iam_member" "deployment" {
  for_each  = local.secrets
  project   = var.project
  secret_id = "ifed-${local.stages[split("/", each.key)[0]]}-${split("/", each.key)[1]}"
  role      = "roles/secretmanager.secretAccessor"
  member    = "serviceAccount:${google_service_account.cd[split("/", each.key)[0]].email}"
}
output "identities" {
  value = { for stage, account in google_service_account.cd : stage => {
    account  = account.email
    provider = google_iam_workload_identity_pool_provider.github[stage].name
  } }
}
