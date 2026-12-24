output "rds_endpoint" {
  description = "두 환경이 공유하는 RDS MySQL writer 호스트 이름"
  value       = module.rds_mysql.endpoint
}

output "rds_port" {
  description = "RDS MySQL writer의 TLS 접속 포트"
  value       = module.rds_mysql.port
}

output "rds_db_name" {
  description = "앱의 MySQL JDBC 연결에 사용할 데이터베이스 이름"
  value       = module.rds_mysql.db_name
}

output "rds_identifier" {
  description = "장애 조치와 운영에 사용할 RDS 인스턴스 식별자"
  value       = module.rds_mysql.identifier
}

output "rds_secret_arn" {
  description = "EKS 관리용 EC2와 External Secrets Operator의 IAM 정책에서 참조하는 RDS 관리형 Secret ARN"
  value       = module.rds_mysql.secret_arn

  precondition {
    condition     = module.rds_mysql.secret_arn != null && module.rds_mysql.secret_arn != ""
    error_message = "EKS가 사용할 RDS 관리형 Secret ARN이 필요합니다."
  }
}

output "valkey_endpoint" {
  description = "두 환경이 공유하는 Valkey primary 호스트 이름"
  value       = module.elasticache_valkey.primary_endpoint_address
}

output "valkey_port" {
  description = "Valkey primary의 TLS 접속 포트"
  value       = module.elasticache_valkey.port
}

output "observability_bucket_name" {
  description = "EKS Loki와 Thanos에 설정할 버킷 이름"
  value       = module.observability_s3.bucket_name
}

output "observability_bucket_arn" {
  description = "EKS Pod Identity 정책에서 참조할 버킷 ARN"
  value       = module.observability_s3.bucket_arn
}

output "observability_bucket_region" {
  description = "EKS Loki와 Thanos S3 클라이언트에 설정할 리전"
  value       = module.observability_s3.bucket_region
}
