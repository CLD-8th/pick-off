output "bucket_name" {
  description = "S3 클라이언트에 설정할 버킷 이름"
  value       = aws_s3_bucket.main.id
}

output "bucket_arn" {
  description = "IAM 정책에서 참조할 버킷 ARN"
  value       = aws_s3_bucket.main.arn
}

output "bucket_region" {
  description = "버킷이 있는 AWS 리전"
  value       = aws_s3_bucket.main.region
}
