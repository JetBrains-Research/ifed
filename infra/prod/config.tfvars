environment     = "prod"
domain_suffix   = "ifed.jbf.app"
kube_zone       = "europe-west4-a"
kube_node_count = 3
kube_autoscaling = {
  min_node_count = 3
  max_node_count = 6
}
kube_machine_type           = "e2-standard-8"
kube_disk_size_gb           = 200
kube_master_ipv4_cidr_block = "172.16.0.16/28"
temporal_db_tier            = "db-custom-2-7680"
enable_binary_auth          = false
# TODO: tighten master_authorized_networks to JetBrains VPN / office CIDRs before
# serving production traffic. Leaving 0.0.0.0/0 for bootstrap unblocks initial
# deploy; GKE still requires GCP IAM + Kubernetes RBAC to reach the API.
master_authorized_networks = [{
  cidr_block   = "0.0.0.0/0"
  display_name = "Allow all"
}]
