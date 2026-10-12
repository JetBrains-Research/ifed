environment     = "stgn"
domain_suffix   = "stgn.ifed.jbf.app"
kube_zone       = "europe-west4-a"
kube_node_count = 3
kube_autoscaling = {
  min_node_count = 3
  max_node_count = 8
}
kube_machine_type           = "e2-standard-4"
kube_disk_size_gb           = 100
kube_master_ipv4_cidr_block = "172.16.0.0/28"
temporal_db_tier            = "db-custom-1-3840"
enable_binary_auth          = false
master_authorized_networks = [{
  cidr_block   = "0.0.0.0/0"
  display_name = "Allow all"
}]
