data "terraform_remote_state" "network" {
  backend = "s3"

  config = {
    bucket = "<tfstate_bucket>"
    key    = "${var.environment}/network/terraform.tfstate"
    region = var.region
  }
}

locals {
  name_prefix = "${var.team_name}-${var.environment}"
  network     = data.terraform_remote_state.network.outputs
}
