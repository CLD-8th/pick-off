variable "owner" {
  type = string

  validation {
    condition     = can(regex("^[a-z]{3}[0-9]{2}$", var.owner))
    error_message = "student_id 는 소문자 3자 + 숫자 2자리 (예: lji15)."
  }
}

variable "team_number" {
  type        = string
  description = "PROJECT 3 팀 번호 — 태그 값이므로 문자열"
}

variable "team_name" {
  type        = string
  default     = "team02"
  description = "PROJECT 3 팀 이름"
}

variable "environment" {
  type    = string
  default = "prod"
}

variable "project" {
  type    = string
  default = "pickoff"
}

variable "region" {
  type    = string
  default = "ap-northeast-2"
}

variable "state_bucket" {
  type        = string
  description = "state 버킷 — remote_state 가 읽는 곳 (backend.tf 와 같은 값)"
}

variable "kubernetes_version" {
  type        = string
  default     = "1.36"
  description = "올릴 때 node_ami_release_version · addon_versions도 같은 버전대로 함께 변경"
}

variable "node_ami_release_version" {
  type        = string
  default     = "1.36.7-20261204"
  description = "관리형 노드 그룹 AMI 버전 - kubernetes_version과 같은 버전대여야 함. 바꾸면 apply 때 노드가 롤링 교체됨 · Karpenter EC2NodeClass 별칭(al2023@v날짜)과 함께 변경"
}

variable "addon_versions" {
  type        = map(string)
  description = "EKS 애드온 버전 고정 - 비워 두면 plan · apply 때마다 최신 버전을 조회해 의도하지 않은 업데이트가 끼어듦. kubernetes_version을 올릴 때 함께 변경 (DaemonSet 애드온은 apply 때 모든 노드에서 Pod 재시작)"
  default = {
    vpc-cni                = "v1.23.3-eksbuild.3"
    eks-pod-identity-agent = "v1.5.0-eksbuild.3"
    kube-proxy             = "v1.36.0-eksbuild.71"
    coredns                = "v1.14.7-eksbuild.42"
    metrics-server         = "v0.9.1-eksbuild.2"
    aws-ebs-csi-driver     = "v1.69.0-eksbuild.1"
  }
}

variable "node_instance_type" {
  type    = string
  default = "t3.medium"
}

variable "node_desired_size" {
  type        = number
  default     = 2
  description = "처음 생성 때 노드 수 — 이후 축소 · 복구는 CLI (모듈이 desired_size 변경을 무시 · min 0 · max 4 는 고정)"
}

variable "enable_ecr_endpoint" {
  type        = bool
  default     = false
  description = "ECR Interface Endpoint 2개(api · dkr) — 시간당 과금 · 기본 false (NAT 경유)"
}

variable "alb_controller_policy_name" {
  type        = string
  default     = "AWSLoadBalancerControllerIAMPolicy"
  description = "계정 공용 고객 관리형 정책 이름 — 담당자가 미리 생성"
}

variable "eks_team_access" {
  description = "Trusted IAM principals and Kubernetes namespaces for EKS team access."
  type = map(object({
    principal_arns = set(string)
    namespaces     = set(string)
  }))
  default = {}

  validation {
    condition = alltrue([
      for role, access in var.eks_team_access :
      contains(["viewer", "operator"], role) &&
      length(access.principal_arns) > 0 &&
      length(access.namespaces) > 0 &&
      alltrue([
        for arn in access.principal_arns :
        can(regex("^arn:aws:iam::[0-9]{12}:(role|user)/[^*?]+$", arn))
      ]) &&
      alltrue([
        for namespace in access.namespaces :
        can(regex("^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$", namespace))
      ])
    ])
    error_message = "Use viewer or operator with explicit IAM user or role ARNs and valid namespace names."
  }
}
