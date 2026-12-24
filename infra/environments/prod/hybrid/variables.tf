variable "team_number" {
  type        = string
  description = "Team 태그에 사용할 프로젝트 팀 번호"
  default     = "32"
  nullable    = false
}

variable "project" {
  type        = string
  description = "Project 태그에 사용할 프로젝트 이름"
  default     = "pickoff"
  nullable    = false
}

variable "environment" {
  type        = string
  description = "Environment 태그에 사용할 환경 이름"
  default     = "prod"
  nullable    = false
}

variable "owner" {
  type        = string
  description = "Owner 태그에 사용할 학생 ID"
  nullable    = false

  validation {
    condition     = can(regex("^[a-z]{3}[0-9]{2}$", var.owner))
    error_message = "owner는 소문자 3자 뒤에 숫자 2자리가 오는 학생 ID여야 합니다."
  }
}

variable "wireguard_source_cidrs" {
  type        = map(string)
  description = "출발지의 고정 이름을 키로, 온프레미스 NAT의 공인 IPv4 CIDR (/32)을 값으로 지정"
  sensitive   = true
  nullable    = false

  validation {
    condition = length(var.wireguard_source_cidrs) > 0 && alltrue([
      for cidr in values(var.wireguard_source_cidrs) : try(cidrnetmask(cidr) == "255.255.255.255", false)
    ])
    error_message = "wireguard_source_cidrs에는 IPv4 /32 CIDR을 하나 이상 지정해야 합니다."
  }
}

variable "service_hostname" {
  type        = string
  description = "foundation에서 서울 리전 ACM 인증서로 검증한 Pick-Off 전체 호스트 이름"
  nullable    = false
}

variable "tunnel_cidr" {
  type        = string
  description = "허브를 경유하는 WireGuard IPv4 대역"
  sensitive   = true
  nullable    = false

  validation {
    condition     = can(cidrnetmask(var.tunnel_cidr))
    error_message = "tunnel_cidr에는 유효한 IPv4 CIDR을 지정해야 합니다."
  }
}

variable "worker_tunnel_cidrs" {
  type        = map(string)
  description = "고정 워커 이름을 키로, WireGuard IPv4 주소 (/32)를 값으로 지정"
  sensitive   = true
  nullable    = false

  validation {
    condition = length(var.worker_tunnel_cidrs) > 0 && alltrue([
      for name in keys(var.worker_tunnel_cidrs) : can(regex("^[a-z][a-z0-9_-]*$", name))
    ])
    error_message = "워커 이름을 하나 이상 지정해야 합니다. 이름은 영문 소문자로 시작하고 소문자, 숫자, 밑줄, 하이픈을 사용할 수 있습니다."
  }

  validation {
    condition     = length(distinct(values(var.worker_tunnel_cidrs))) == length(var.worker_tunnel_cidrs)
    error_message = "각 워커에는 서로 다른 WireGuard 주소를 지정해야 합니다."
  }

  validation {
    # 워커 주소에 터널 프리픽스를 적용했을 때 네트워크 주소가 같아야 한다.
    condition = alltrue([
      for cidr in values(var.worker_tunnel_cidrs) : try(
        cidrnetmask(cidr) == "255.255.255.255" &&
        cidrhost("${cidrhost(cidr, 0)}/${split("/", var.tunnel_cidr)[1]}", 0) == cidrhost(var.tunnel_cidr, 0),
        false
      )
    ])
    error_message = "워커 주소는 tunnel_cidr에 속하는 IPv4 /32여야 합니다."
  }
}

variable "big_match_app_namespace" {
  type        = string
  default     = "pickoff"
  description = "빅매치 워커를 실행하는 EKS 앱의 namespace"
}

variable "big_match_app_service_account" {
  type        = string
  default     = "pickoff-app"
  description = "EKS 앱 매니페스트의 ServiceAccount 이름"
}
