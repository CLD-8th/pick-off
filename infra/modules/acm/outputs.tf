## outputs.tf
# Output 정의

# 인증서 ARN
output "certificate_arn" {
  value       = aws_acm_certificate_validation.this.certificate_arn
  description = "The validated ACM certificate ARN"
}