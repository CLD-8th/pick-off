variable "name" {
  type        = string
  description = "RDS 인스턴스 식별자 및 DB 서브넷 그룹 이름"
  nullable    = false

  validation {
    condition     = length(var.name) <= 63 && can(regex("^[a-z][a-z0-9]*(-[a-z0-9]+)*$", var.name))
    error_message = "name은 영문 소문자로 시작하고 소문자, 숫자, 단일 하이픈으로 이루어진 63자 이하여야 합니다."
  }
}

variable "subnet_ids" {
  type        = set(string)
  description = "network 루트에서 가져온 서로 다른 가용 영역의 격리 서브넷 ID"
  nullable    = false

  validation {
    condition = length(var.subnet_ids) >= 2 && alltrue([
      for id in var.subnet_ids : can(regex("^subnet-([0-9a-f]{8}|[0-9a-f]{17})$", id))
    ])
    error_message = "subnet_ids에는 서로 다른 유효한 서브넷 ID가 2개 이상 필요합니다."
  }
}

variable "security_group_id" {
  type        = string
  description = "network 루트에서 가져온 RDS 전용 보안 그룹 ID"
  nullable    = false

  validation {
    condition     = can(regex("^sg-([0-9a-f]{8}|[0-9a-f]{17})$", var.security_group_id))
    error_message = "security_group_id는 유효한 보안 그룹 ID여야 합니다."
  }
}

variable "engine_version" {
  type        = string
  description = "mysql8.4 파라미터 그룹과 함께 사용할 MySQL 8.4 릴리스"
  default     = "8.4"
  nullable    = false

  validation {
    condition     = can(regex("^8\\.4(\\.[0-9]+)?$", var.engine_version))
    error_message = "engine_version은 8.4 또는 8.4.x 형식이어야 합니다."
  }
}

variable "instance_class" {
  type        = string
  description = "배포 리전에서 MySQL 8.4 Multi-AZ를 지원하는 RDS 인스턴스 클래스"
  nullable    = false
}

variable "db_name" {
  type        = string
  description = "인스턴스 생성 시 만들 서비스 데이터베이스 이름"
  nullable    = false

  validation {
    condition     = can(regex("^[A-Za-z][A-Za-z0-9_]{0,63}$", var.db_name))
    error_message = "db_name은 영문자로 시작하고 영문자, 숫자, 밑줄로 이루어진 64자 이하여야 합니다."
  }
}

variable "username" {
  type        = string
  description = "RDS 마스터 계정 이름"
  nullable    = false

  validation {
    condition     = can(regex("^[A-Za-z][A-Za-z0-9_]{0,15}$", var.username))
    error_message = "username은 영문자로 시작하고 영문자, 숫자, 밑줄로 이루어진 16자 이하여야 합니다."
  }
}

variable "allocated_storage" {
  type        = number
  description = "초기 스토리지 크기 (GiB)"
  default     = 20
  nullable    = false

  validation {
    condition     = var.allocated_storage >= 1 && var.allocated_storage == floor(var.allocated_storage)
    error_message = "allocated_storage는 양의 정수여야 합니다."
  }

  validation {
    condition     = !contains(["gp2", "gp3"], var.storage_type) || var.allocated_storage >= 20
    error_message = "gp2와 gp3는 최소 20 GiB가 필요합니다."
  }
}

variable "max_allocated_storage" {
  type        = number
  description = "자동 스토리지 확장의 상한 (GiB). 생략하면 자동 확장을 사용하지 않는다."
  default     = null

  validation {
    condition = var.max_allocated_storage == null ? true : (
      var.max_allocated_storage == floor(var.max_allocated_storage) &&
      var.max_allocated_storage >= ceil(var.allocated_storage * 1.1)
    )
    error_message = "max_allocated_storage는 초기 스토리지보다 최소 10% 큰 정수여야 합니다."
  }
}

variable "storage_type" {
  type        = string
  description = "RDS 스토리지 유형"
  default     = "gp3"
  nullable    = false
}

variable "backup_retention_period" {
  type        = number
  description = "시점 복구(PITR)를 위한 자동 백업 보존 일수"
  default     = 7
  nullable    = false

  validation {
    condition = (
      var.backup_retention_period >= 1 &&
      var.backup_retention_period <= 35 &&
      var.backup_retention_period == floor(var.backup_retention_period)
    )
    error_message = "backup_retention_period는 1~35일 사이의 정수여야 합니다."
  }
}

variable "deletion_protection" {
  type        = bool
  description = "RDS 인스턴스 삭제 보호 활성화 여부"
  default     = true
  nullable    = false
}

variable "final_snapshot_identifier" {
  type        = string
  description = "인스턴스 삭제 시 생성할 최종 스냅샷의 미사용 식별자"
  nullable    = false

  validation {
    condition     = length(var.final_snapshot_identifier) <= 255 && can(regex("^[A-Za-z][A-Za-z0-9]*(-[A-Za-z0-9]+)*$", var.final_snapshot_identifier))
    error_message = "final_snapshot_identifier는 영문자로 시작하고 영문자, 숫자, 단일 하이픈으로 이루어진 255자 이하여야 합니다."
  }
}
