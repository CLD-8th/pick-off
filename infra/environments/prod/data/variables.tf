variable "region" {
  type        = string
  description = "team02 prod 상태와 리소스가 위치한 AWS 리전"
  default     = "ap-northeast-2"
  nullable    = false

  validation {
    condition     = var.region == "ap-northeast-2"
    error_message = "이 data 루트의 리전은 ap-northeast-2여야 합니다."
  }
}

variable "team_name" {
  type        = string
  description = "리소스 이름 접두사에 사용할 PROJECT 3 팀 이름"
  default     = "team02"
  nullable    = false

  validation {
    condition     = var.team_name == "team02"
    error_message = "이 data 루트의 team_name은 team02여야 합니다."
  }
}

variable "team_number" {
  type        = string
  description = "Team 태그에 사용할 PROJECT 3 팀 번호"
  default     = "32"
  nullable    = false

  validation {
    condition     = var.team_number == "32"
    error_message = "PROJECT 3에서 2팀의 Team 태그는 32여야 합니다."
  }
}

variable "project" {
  type        = string
  default     = "pickoff"
  description = "프로젝트 이름"
}

variable "environment" {
  type        = string
  description = "리소스 이름, 태그, 원격 상태 경로에 사용할 환경"
  default     = "prod"
  nullable    = false

  validation {
    condition     = var.environment == "prod"
    error_message = "이 data 루트의 environment는 prod여야 합니다."
  }
}

variable "owner" {
  type        = string
  description = "Owner 태그에 사용하는 data 루트 담당자의 학생 ID"
  nullable    = false

  validation {
    condition     = can(regex("^[a-z]{3}[0-9]{2}$", var.owner))
    error_message = "owner는 영문 소문자 3자와 숫자 2자리로 이루어진 학생 ID여야 합니다."
  }
}

variable "mysql_db_name" {
  type        = string
  description = "두 환경의 앱이 사용할 MySQL 데이터베이스 이름"
  default     = "pickoff"
  nullable    = false
}

variable "mysql_username" {
  type        = string
  description = "RDS가 관리형 Secret에 기록할 MySQL 마스터 사용자 이름"
  default     = "admin"
  nullable    = false
}

variable "mysql_engine_version" {
  type        = string
  description = "사용할 MySQL 8.4 릴리스"
  default     = "8.4"
  nullable    = false
}

variable "mysql_instance_class" {
  type        = string
  description = "MySQL 8.4 Multi-AZ DB 인스턴스 클래스"
  default     = "db.t4g.small"
  nullable    = false
}

variable "mysql_allocated_storage" {
  type        = number
  description = "초기 RDS 스토리지 (GiB)"
  default     = 20
  nullable    = false
}

variable "mysql_max_allocated_storage" {
  type        = number
  description = "RDS 자동 스토리지 확장의 상한 (GiB). 초기 크기보다 최소 10% 커야 한다. null이면 자동 확장을 끈다."
  default     = 40
}

variable "mysql_storage_type" {
  type        = string
  description = "RDS 스토리지 유형"
  default     = "gp3"
  nullable    = false
}

variable "mysql_backup_retention_period" {
  type        = number
  description = "시점 복구용 자동 백업 보존 일수"
  default     = 7
  nullable    = false
}

variable "mysql_deletion_protection" {
  type        = bool
  description = "RDS 인스턴스 삭제 보호 설정"
  default     = true
  nullable    = false
}

variable "mysql_final_snapshot_identifier" {
  type        = string
  description = "RDS 인스턴스 삭제 시 생성할 최종 스냅샷의 미사용 식별자"
  default     = "team02-prod-mysql-final"
  nullable    = false
}

variable "valkey_node_type" {
  type        = string
  description = "Valkey primary와 replica에 사용할 노드 타입"
  default     = "cache.t4g.micro"
  nullable    = false
}

variable "observability_bucket_date" {
  type        = string
  description = "관측 데이터 버킷의 이름에 고정할 최초 생성일(YYYYMMDD)"
  nullable    = false

  validation {
    condition = can(formatdate("YYYYMMDD", format("%s-%s-%sT00:00:00Z",
      substr(var.observability_bucket_date, 0, 4),
      substr(var.observability_bucket_date, 4, 2),
      substr(var.observability_bucket_date, 6, 2),
    ))) && can(regex("^[0-9]{8}$", var.observability_bucket_date))
    error_message = "observability_bucket_date에는 YYYYMMDD 형식의 유효한 날짜를 입력하세요."
  }
}
