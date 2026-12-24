## variables.tf
# 변수 정의

variable "team_name" {
  type        = string
  description = "PROJECT 3 팀 이름 - team0N 형태"
}

variable "environment" {
  type = string
}

variable "vpc_id" {
  description = "VPC ID"
  type        = string
}

variable "subnet_ids" {
  description = "NACL을 연결할 서브넷 ID 목록"
  type        = list(string)
}

variable "client_cidrs" {
  description = "지정 포트로 들어올 수 있는 대역 — 키는 규칙 이름에 쓰임 (예: { private-a = \"10.212.10.0/24\", tunnel = \"10.250.212.0/24\" })"
  type        = map(string)
}

variable "peer_cidrs" {
  description = "모든 트래픽을 주고받을 수 있는 같은 계층 서브넷 대역 (Multi-AZ 복제 경로용)"
  type        = map(string)
  default     = {}
}

variable "ports" {
  description = "클라이언트에게 열 TCP 포트 — 키는 규칙 이름에 쓰임"
  type        = map(number)
  default = {
    db    = 3306
    cache = 6379
  }
}