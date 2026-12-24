output "endpoint" {
  description = "온프레미스와 EKS가 공유하는 MySQL writer 호스트 이름"
  value       = aws_db_instance.main.address
}

output "port" {
  description = "MySQL writer 접속 포트"
  value       = aws_db_instance.main.port
}

output "db_name" {
  description = "JDBC 연결에 사용할 데이터베이스 이름"
  value       = aws_db_instance.main.db_name
}

output "identifier" {
  description = "장애 조치와 운영 상태 확인에 사용할 RDS 인스턴스 식별자"
  value       = aws_db_instance.main.identifier
}

output "secret_arn" {
  description = "ESO와 IAM 정책에서 참조할 RDS 관리형 마스터 Secret ARN"
  value       = one(aws_db_instance.main.master_user_secret[*].secret_arn)
}
