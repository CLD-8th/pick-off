module "alert" {
  source = "../../../modules/alert"

  name_prefix = local.name_prefix
  account_id  = local.account_id
  partition   = local.partition
  region      = local.region
  owner       = var.owner

  # ALB 및 대상 그룹 정보
  load_balancer_arn_suffix       = local.hybrid.load_balancer_arn_suffix
  onprem_target_group_arn_suffix = local.hybrid.onprem_target_group_arn_suffix
  eks_target_group_arn_suffix    = local.hybrid.eks_target_group_arn_suffix

  # 가중치 변경 Lambda 정보
  switch_lambda_function_name = split(":", local.hybrid.switch_lambda_arn)[6]

  # RDS 정보
  rds_identifier = local.database.rds_identifier

  # IAM Permissions Boundary
  permissions_boundary_arn = local.permissions_boundary_arn

  # Slack 및 비상 이메일 설정
  slack_alerts_secret_arn = local.foundation.slack_alerts_secret_arn
  emergency_emails        = var.emergency_emails
}

module "cloudwatch_dashboard" {
  source = "../../../modules/cloudwatch-dashboard"

  name   = "${local.name_prefix}-dashboard"
  region = local.region

  load_balancer_arn_suffix       = local.hybrid.load_balancer_arn_suffix
  onprem_target_group_arn_suffix = local.hybrid.onprem_target_group_arn_suffix
  eks_target_group_arn_suffix    = local.hybrid.eks_target_group_arn_suffix
  rds_identifier                 = local.database.rds_identifier
  valkey_cache_cluster_ids       = data.aws_elasticache_replication_group.valkey.member_clusters
}
