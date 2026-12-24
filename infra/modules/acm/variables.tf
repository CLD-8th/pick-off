## variables.tf
# 변수 정의

variable "domain_name" {
  type        = string
  description = "Base domain name (e.g., <base_domain>)"
}

variable "subdomain_name" {
  type        = string
  description = "Full subdomain name (e.g., pickoff.<base_domain>)"
}

variable "zone_id" {
  type        = string
  description = "Route 53 Hosted Zone ID for DNS validation"
}