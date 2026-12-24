## outputs.tf
# Output 정의

# CloudFront Domain Name
output "cloudfront_domain_name" {
  value       = module.failover_dns.cloudfront_domain_name
  description = "CloudFront distribution domain name"
}

# 정적 페이지 S3 버킷 이름
output "s3_bucket_name" {
  value       = module.failover_dns.s3_bucket_name
  description = "S3 bucket name for static error pages"
}