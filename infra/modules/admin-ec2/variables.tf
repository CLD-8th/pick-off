variable "name" {
  type        = string
  description = "인스턴스 · 역할 · 프로파일 이름 (예: team02-prod-admin)"
}

variable "ami_id" {
  type        = string
  description = "관리용 EC2에 사용할 AMI ID"
}

variable "subnet_id" {
  type        = string
  description = "프라이빗 서브넷 — network 루트의 private_subnet_ids[0]"
}

variable "security_group_id" {
  type        = string
  description = "admin-sg — network 루트의 admin_sg_id (인바운드 없음)"
}

variable "permissions_boundary_arn" {
  type        = string
  description = "역할 권한 경계 — <permissions_boundary> ARN"
}

variable "rds_secret_arn" {
  type        = string
  description = "RDS 관리형 암호의 비밀 ARN — data 루트의 rds_secret_arn (GetSecretValue 허용 대상)"
}

variable "instance_type" {
  type    = string
  default = "t3.medium"
}
