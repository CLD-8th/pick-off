## outputs.tf
# Output 정의

output "vpc_id" {
  value = aws_vpc.this.id
}

output "vpc_cidr" {
  value = aws_vpc.this.cidr_block
}

output "azs" {
  value = var.azs
}

output "public_subnet_ids" {
  description = "AZ 순서(a · c)대로 — LB 가 들어갈 곳"
  value       = [for az in var.azs : aws_subnet.this["public-${substr(az, -1, 1)}"].id]
}

output "private_subnet_ids" {
  description = "AZ 순서대로 — 노드 · 관리용 EC2"
  value       = [for az in var.azs : aws_subnet.this["private-${substr(az, -1, 1)}"].id]
}

output "isolated_subnet_ids" {
  description = "AZ 순서대로 — RDS · ElastiCache"
  value       = [for az in var.azs : aws_subnet.this["isolated-${substr(az, -1, 1)}"].id]
}

output "public_route_table_ids" {
  description = "ALB에서 온프레미스로 가는 경로를 추가할 퍼블릭 라우팅 테이블 ID 목록"
  value       = [aws_route_table.public.id]
}

output "private_route_table_ids" {
  description = "Gateway Endpoint 가 경로를 넣을 라우팅 테이블"
  value       = [for az in var.azs : aws_route_table.private[substr(az, -1, 1)].id]
}

output "isolated_route_table_ids" {
  description = "RDS와 Valkey의 온프레미스 응답 경로를 추가할 격리 라우팅 테이블 ID 목록"
  value       = [aws_route_table.isolated.id]
}

output "nat_enabled" {
  value = var.enable_nat
}

# 계층별 서브넷 정보 — 키는 local.subnets 와 같음(private-a, isolated-c …)
output "private_subnet_cidrs" {
  description = "프라이빗 서브넷 대역 (키 → CIDR)"
  value       = { for k, v in local.subnets : k => aws_subnet.this[k].cidr_block if v.tier == "private" }
}

output "isolated_subnet_cidrs" {
  description = "격리 서브넷 대역 (키 → CIDR)"
  value       = { for k, v in local.subnets : k => aws_subnet.this[k].cidr_block if v.tier == "isolated" }
}