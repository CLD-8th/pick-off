module "plan_ci_iam" {
  source = "../../../modules/plan-ci-iam"

  owner       = var.owner
  team_number = var.team_number
  team_name   = var.team_name
  region      = var.region

  github_id       = var.github_id
  github_owner_id = var.github_owner_id
  state_bucket    = var.state_bucket

}
