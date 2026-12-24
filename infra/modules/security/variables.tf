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
  type = string
}

variable "db_port" {
  type    = number
  default = 3306
}

variable "cache_port" {
  type    = number
  default = 6379
}