variable "name" {
  type        = string
  description = "복제 그룹과 서브넷 그룹에 사용할 리소스 이름"
  nullable    = false

  validation {
    condition     = length(var.name) <= 40 && can(regex("^team[0-9]{2}-prod-[a-z0-9]+(-[a-z0-9]+)*$", var.name))
    error_message = "name은 teamNN-prod-로 시작하는 40자 이하의 소문자·숫자·하이픈 이름이어야 합니다."
  }
}

variable "node_type" {
  type        = string
  description = "두 Valkey 노드에 사용할 ElastiCache 노드 타입"
  nullable    = false

  validation {
    condition     = can(regex("^cache[.][a-z0-9]+[.][a-z0-9]+$", var.node_type))
    error_message = "node_type은 cache.t4g.micro처럼 ElastiCache 노드 타입 형식이어야 합니다."
  }
}

variable "subnet_ids" {
  type        = set(string)
  description = "network 루트에서 전달하는 서로 다른 가용 영역의 격리 서브넷 ID"
  nullable    = false

  validation {
    condition = length(var.subnet_ids) >= 2 && alltrue([
      for id in var.subnet_ids : can(regex("^subnet-([0-9a-f]{8}|[0-9a-f]{17})$", id))
    ])
    error_message = "subnet_ids에는 서로 다른 AWS 서브넷 ID가 두 개 이상 필요합니다."
  }
}

variable "security_group_id" {
  type        = string
  description = "network 루트에서 관리하는 Valkey 보안 그룹 ID"
  nullable    = false

  validation {
    condition     = can(regex("^sg-([0-9a-f]{8}|[0-9a-f]{17})$", var.security_group_id))
    error_message = "security_group_id에는 유효한 AWS 보안 그룹 ID를 지정해야 합니다."
  }
}
