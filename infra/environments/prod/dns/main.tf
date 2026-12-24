## main.tf
# failover-dns 모듈 호출

# foundation 루트 Remote State 참조
data "terraform_remote_state" "foundation" {
  backend = "s3"
  config = {
    bucket = "<tfstate_bucket>"
    key    = "prod/foundation/terraform.tfstate"
    region = "ap-northeast-2"
  }
}

# ALB 조회
data "aws_lb" "alb" {
  name = "${var.team_name}-${var.environment}-alb"
}

# 장애 조치 DNS 모듈 호출
module "failover_dns" {
  source = "../../../modules/failover-dns"

  project                               = var.project
  team_name                             = var.team_name
  environment                           = var.environment
  domain_name                           = var.domain_name
  static_bucket_date                    = var.static_bucket_date
  foundation_cloudfront_certificate_arn = data.terraform_remote_state.foundation.outputs.cloudfront_certificate_arn
  alb_dns_name                          = data.aws_lb.alb.dns_name
  alb_zone_id                           = data.aws_lb.alb.zone_id
}