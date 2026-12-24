## main.tf
# S3 버킷 - 장애 조치용 정적 페이지 버킷
# CloudFront 배포
# Route 53 레코드 - 장애 조치 라우팅

# 기존 호스팅 영역 조회
data "aws_route53_zone" "main" {
  name         = var.domain_name
  private_zone = false
}

locals {
  subdomain                    = "${var.project}.${var.domain_name}"
  static_bucket_name           = "${var.team_name}-static-${var.static_bucket_date}"
  cloudfront_distribution_name = "${var.team_name}-${var.environment}-cfd"
}

# 1. S3 버킷 - 장애 조치용 정적 페이지
resource "aws_s3_bucket" "static_error" {
  bucket = local.static_bucket_name

  tags = {
    Name = local.static_bucket_name
  }
}

resource "aws_s3_bucket_versioning" "this" {
  bucket = aws_s3_bucket.static_error.id

  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "this" {
  bucket = aws_s3_bucket.static_error.id

  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
    bucket_key_enabled = true
  }
}

resource "aws_s3_bucket_public_access_block" "this" {
  bucket                  = aws_s3_bucket.static_error.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "this" {
  bucket = aws_s3_bucket.static_error.id
  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

# S3 버킷 정책 - CloudFront 배포만 허용
data "aws_iam_policy_document" "cf_access" {
  statement {
    sid     = "AllowCloudFrontServicePrincipal"
    effect  = "Allow"
    actions = ["s3:GetObject"]
    principals {
      type        = "Service"
      identifiers = ["cloudfront.amazonaws.com"]
    }
    resources = ["${aws_s3_bucket.static_error.arn}/*"]
    condition {
      test     = "StringEquals"
      variable = "AWS:SourceArn"
      values   = [aws_cloudfront_distribution.cf.arn]
    }
  }
}

resource "aws_s3_bucket_policy" "cf_access" {
  bucket = aws_s3_bucket.static_error.id
  policy = data.aws_iam_policy_document.cf_access.json
}

# 2. CloudFront 배포 및 S3 OAC 정책
resource "aws_cloudfront_origin_access_control" "oac" {
  name                              = "${local.static_bucket_name}-oac"
  description                       = "OAC for static error S3 bucket"
  origin_access_control_origin_type = "s3"
  signing_behavior                  = "always"
  signing_protocol                  = "sigv4"
}

resource "aws_cloudfront_distribution" "cf" {
  enabled             = true
  is_ipv6_enabled     = true
  comment             = local.cloudfront_distribution_name
  default_root_object = "index.html"
  aliases             = [local.subdomain]

  origin {
    domain_name              = aws_s3_bucket.static_error.bucket_regional_domain_name
    origin_id                = "S3-${local.static_bucket_name}"
    origin_access_control_id = aws_cloudfront_origin_access_control.oac.id
  }

  default_cache_behavior {
    allowed_methods        = ["GET", "HEAD"]
    cached_methods         = ["GET", "HEAD"]
    target_origin_id       = "S3-${local.static_bucket_name}"
    viewer_protocol_policy = "redirect-to-https"

    forwarded_values {
      query_string = false
      cookies {
        forward = "none"
      }
    }
  }

  restrictions {
    geo_restriction {
      restriction_type = "none"
    }
  }

  viewer_certificate {
    cloudfront_default_certificate = false
    acm_certificate_arn            = var.foundation_cloudfront_certificate_arn
    ssl_support_method             = "sni-only"
    minimum_protocol_version       = "TLSv1.2_2021"
  }

  custom_error_response {
    error_code            = 403
    response_code         = 404
    response_page_path    = "/error.html"
    error_caching_min_ttl = 10
  }
}

# 3. Route 53 헬스 체크 및 장애 조치 레코드
resource "aws_route53_health_check" "backend" {
  for_each = toset(["onprem", "eks"])

  type              = "HTTP"
  fqdn              = var.alb_dns_name
  port              = 80
  resource_path     = "/readyz?target=${each.key}"
  failure_threshold = 3
  request_interval  = 30

  tags = {
    Name = "${var.team_name}-${var.environment}-route53-${each.key}-health-check"
  }
}

resource "aws_route53_health_check" "primary_health" {
  type                   = "CALCULATED"
  child_health_threshold = 1
  child_healthchecks     = [for check in aws_route53_health_check.backend : check.id]

  tags = {
    Name = "${var.team_name}-${var.environment}-route53-primary-health-check"
  }

  lifecycle {
    create_before_destroy = true
  }
}

resource "aws_route53_record" "primary" {
  zone_id         = data.aws_route53_zone.main.zone_id
  name            = local.subdomain
  type            = "A"
  set_identifier  = "${var.team_name}-${var.environment}-primary"
  health_check_id = aws_route53_health_check.primary_health.id

  failover_routing_policy {
    type = "PRIMARY"
  }

  alias {
    name                   = var.alb_dns_name
    zone_id                = var.alb_zone_id
    evaluate_target_health = false
  }
}

resource "aws_route53_record" "secondary" {
  zone_id        = data.aws_route53_zone.main.zone_id
  name           = local.subdomain
  type           = "A"
  set_identifier = "${var.team_name}-${var.environment}-secondary"

  failover_routing_policy {
    type = "SECONDARY"
  }

  alias {
    name                   = aws_cloudfront_distribution.cf.domain_name
    zone_id                = aws_cloudfront_distribution.cf.hosted_zone_id
    evaluate_target_health = false
  }
}