# External Application Load Balancer for GKE services
# Uses Network Endpoint Groups (NEGs) for native GKE integration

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
  description = "Name for the load balancer resources"
  type        = string
}

variable "neg_name" {
  description = "Name of the NEG created by GKE (must match the cloud.google.com/neg annotation)"
  type        = string
}

variable "port" {
  description = "Backend service port"
  type        = number
}

variable "health_check_path" {
  description = "Path for health check"
  type        = string
  default     = "/ping"
}

variable "domain" {
  description = "Domain for managed SSL certificate"
  type        = string
}

variable "network" {
  description = "VPC network name"
  type        = string
}

locals {
  resource_prefix = "${var.name}-${var.environment}"
}

# Firewall rule to allow GCP health check traffic to pods
resource "google_compute_firewall" "health_check" {
  name    = "${local.resource_prefix}-allow-health-check"
  network = var.network
  project = var.project

  allow {
    protocol = "tcp"
    ports    = [tostring(var.port)]
  }

  # GCP health check IP ranges (safe to allow broadly since these are Google-owned)
  source_ranges = ["35.191.0.0/16", "130.211.0.0/22"]
}

# Reserve a global external IP address
resource "google_compute_global_address" "this" {
  name         = "${local.resource_prefix}-ip"
  address_type = "EXTERNAL"
}

# Health check for the backend service
resource "google_compute_health_check" "this" {
  name               = "${local.resource_prefix}-hc"
  check_interval_sec = 10
  timeout_sec        = 5

  http_health_check {
    port         = var.port
    request_path = var.health_check_path
  }
}

# Get the NEG created by GKE
data "google_compute_network_endpoint_group" "neg" {
  name    = var.neg_name
  zone    = "${var.region}-a"
  project = var.project
}

# Backend service pointing to the NEG
resource "google_compute_backend_service" "this" {
  name                  = "${local.resource_prefix}-backend"
  protocol              = "HTTP"
  port_name             = "http"
  timeout_sec           = 660
  load_balancing_scheme = "EXTERNAL_MANAGED"
  health_checks         = [google_compute_health_check.this.id]

  backend {
    group                 = data.google_compute_network_endpoint_group.neg.id
    balancing_mode        = "RATE"
    max_rate_per_endpoint = 100
  }

  log_config {
    enable      = true
    sample_rate = 1.0
  }
}

resource "google_compute_url_map" "this" {
  name            = "${local.resource_prefix}-urlmap"
  default_service = google_compute_backend_service.this.id
}

resource "google_compute_url_map" "https_redirect" {
  name = "${local.resource_prefix}-https-redirect"

  default_url_redirect {
    https_redirect         = true
    redirect_response_code = "MOVED_PERMANENTLY_DEFAULT"
    strip_query            = false
  }
}

# HTTP proxy for redirecting to HTTPS
resource "google_compute_target_http_proxy" "this" {
  name    = "${local.resource_prefix}-http-proxy"
  url_map = google_compute_url_map.https_redirect.id
}

# HTTP forwarding rule (redirects to HTTPS)
resource "google_compute_global_forwarding_rule" "http" {
  name                  = "${local.resource_prefix}-http-fwd"
  target                = google_compute_target_http_proxy.this.id
  port_range            = "80"
  ip_address            = google_compute_global_address.this.address
  load_balancing_scheme = "EXTERNAL_MANAGED"
}

# Managed SSL certificate
resource "google_compute_managed_ssl_certificate" "this" {
  name = "${local.resource_prefix}-cert"

  managed {
    domains = [var.domain]
  }
}

resource "google_compute_target_https_proxy" "this" {
  name             = "${local.resource_prefix}-https-proxy"
  url_map          = google_compute_url_map.this.id
  ssl_certificates = [google_compute_managed_ssl_certificate.this.id]
}

resource "google_compute_global_forwarding_rule" "https" {
  name                  = "${local.resource_prefix}-https-fwd"
  target                = google_compute_target_https_proxy.this.id
  port_range            = "443"
  ip_address            = google_compute_global_address.this.address
  load_balancing_scheme = "EXTERNAL_MANAGED"
}

output "external_ip" {
  description = "External IP address of the load balancer"
  value       = google_compute_global_address.this.address
}

output "https_url" {
  description = "HTTPS URL for the load balancer"
  value       = "https://${var.domain}"
}
