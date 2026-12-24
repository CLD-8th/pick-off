output "cluster_name" {
  value = module.eks.cluster_name
}

output "cluster_endpoint" {
  description = "프라이빗 엔드포인트 — VPC 안(관리용 EC2)에서만 닿음"
  value       = module.eks.cluster_endpoint
}

output "cluster_security_group_id" {
  description = "모듈이 만든 클러스터 SG (admin-sg -> 443 규칙)"
  value       = module.eks.cluster_security_group_id
}

output "node_security_group_id" {
  description = "노드 SG — db-sg · cache-sg 규칙의 소스"
  value       = module.eks.node_security_group_id
}

output "admin_instance_id" {
  description = "Session Manager 대상"
  value       = module.admin_ec2.instance_id
}

output "admin_role_arn" {
  value = module.admin_ec2.role_arn
}

output "pod_identity_roles" {
  description = "Pod Identity 역할 — ServiceAccount와 IAM 역할 ARN 연결"
  value = merge({
    "kube-system/aws-load-balancer-controller" = aws_iam_role.alb_controller.arn
    "kube-system/ebs-csi-controller-sa"        = aws_iam_role.ebs_csi.arn
    "kube-system/karpenter"                    = module.karpenter.iam_role_arn
  }, { for sa, role in aws_iam_role.observability : "${local.observability_namespace}/${sa}" => role.arn })
}

output "kubeconfig_command" {
  description = "관리용 EC2 에서 실행"
  value       = "aws eks update-kubeconfig --region ${var.region} --name ${module.eks.cluster_name}"
}

output "eks_team_role_arns" {
  description = "IAM role ARNs for EKS viewer and operator access."
  value       = { for role, iam_role in aws_iam_role.eks_team : role => iam_role.arn }
}

output "karpenter" {
  description = "Manifest에 넣을 값 - values의 settings.interruptionQueue · EC2NodeClass의 spec.role"
  value = {
    interruption_queue = module.karpenter.queue_name
    node_role_name     = module.karpenter.node_iam_role_name
  }
}
