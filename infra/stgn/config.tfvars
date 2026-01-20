environment       = "stgn"
domain_suffix     = "stgn.ifed.jbf.app"
kube_zone         = "europe-west4-a"
kube_node_count   = 3
kube_machine_type = "e2-medium"
kube_disk_size_gb = 100
temporal_db_tier  = "db-custom-1-3840"
master_authorized_networks = [{
  cidr_block   = "0.0.0.0/0"
  display_name = "Allow all"
}]
