module "hub_ec2" {
  source = "../../../modules/hub-ec2"

  name_prefix              = local.name_prefix
  vpc_id                   = local.network.vpc_id
  subnet_id                = data.aws_subnet.hub.id
  permissions_boundary_arn = local.permissions_boundary_arn
  wireguard_source_cidrs   = var.wireguard_source_cidrs

  route_table_ids = setunion(
    toset(local.network.public_route_table_ids),
    toset(local.network.isolated_route_table_ids),
  )
  tunnel_cidr             = var.tunnel_cidr
  worker_tunnel_cidrs     = var.worker_tunnel_cidrs
  db_security_group_id    = local.network.db_sg_id
  cache_security_group_id = local.network.cache_sg_id
}

module "alb" {
  source = "../../../modules/alb"

  name_prefix           = local.name_prefix
  vpc_id                = local.network.vpc_id
  vpc_cidr              = local.network.vpc_cidr
  public_subnet_ids     = local.network.public_subnet_ids
  certificate_arn       = data.terraform_remote_state.foundation.outputs.alb_certificate_arn
  service_hostname      = var.service_hostname
  hub_security_group_id = module.hub_ec2.hub_security_group_id
  worker_tunnel_cidrs   = var.worker_tunnel_cidrs
}

module "cloudwatch_sns" {
  source = "../../../modules/cloudwatch-sns"

  name_prefix                    = local.name_prefix
  account_id                     = local.account_id
  partition                      = local.partition
  region                         = local.region
  load_balancer_arn_suffix       = module.alb.load_balancer_arn_suffix
  onprem_target_group_arn_suffix = module.alb.onprem_target_group_arn_suffix
  slow_threshold_seconds         = 1

  # 팀 전환표와 35강 기준으로 3개 구간 중 2개를 적용한다.
  slow_datapoints_to_alarm = 2

  # 팀 목표 수치 기준으로 최근 10개 구간 중 8개에서 p95가 0.5초 이하여야 한다.
  slow_recovery_threshold_seconds   = 0.5
  slow_recovery_datapoints_to_alarm = 8
}

module "alb_weight_lambda" {
  source = "../../../modules/lambda"

  name_prefix              = local.name_prefix
  account_id               = local.account_id
  partition                = local.partition
  region                   = local.region
  permissions_boundary_arn = local.permissions_boundary_arn
  listener_rule_arn        = module.alb.listener_rule_arn
  onprem_target_group_arn  = module.alb.onprem_target_group_arn
  eks_target_group_arn     = module.alb.eks_target_group_arn
  topic_arn                = module.cloudwatch_sns.topic_arn
  alarm_arns               = module.cloudwatch_sns.alarm_arns
  slack_webhook_secret_arn = data.aws_secretsmanager_secret.slack_deploy.arn
  alarm_names = {
    slow          = module.cloudwatch_sns.slow_alarm_name
    down          = module.cloudwatch_sns.down_alarm_name
    slow_recovery = module.cloudwatch_sns.slow_recovery_alarm_name
    down_recovery = module.cloudwatch_sns.down_recovery_alarm_name
  }

  big_match_app = {
    cluster_name    = data.terraform_remote_state.eks.outputs.cluster_name
    namespace       = var.big_match_app_namespace
    service_account = var.big_match_app_service_account
  }
}
