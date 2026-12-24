output "primary_endpoint_address" {
  description = "온프레미스와 EKS의 앱이 읽기와 쓰기에 사용하는 Valkey primary DNS 이름"
  value       = aws_elasticache_replication_group.main.primary_endpoint_address
}

output "port" {
  description = "Valkey primary의 TLS 접속 포트"
  value       = aws_elasticache_replication_group.main.port
}
