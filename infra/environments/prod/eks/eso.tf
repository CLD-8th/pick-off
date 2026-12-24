# External Secrets Operator 역할 — Secrets Manager 의 RDS 관리형 비밀 · 앱 비밀 · Slack 경보 알림 Webhook 비밀을 읽음
data "aws_iam_policy_document" "eso" {
  statement {
    sid       = "ReadRdsManagedSecret"
    effect    = "Allow"
    actions   = ["secretsmanager:GetSecretValue", "secretsmanager:DescribeSecret"]
    resources = [local.db.rds_secret_arn]
  }

  # foundation 루트에서 만든 비밀 — 앱 비밀 값(pickoff-app) · Slack 경보 알림 Webhook(slack-webhook-alerts)
  statement {
    sid     = "ReadFoundationSecrets"
    effect  = "Allow"
    actions = ["secretsmanager:GetSecretValue", "secretsmanager:DescribeSecret"]
    resources = [
      local.foundation.app_secret_arn,
      local.foundation.slack_alerts_secret_arn,
    ]
  }
}

resource "aws_iam_role" "eso" {
  name                 = "${local.name_prefix}-eso-role"
  assume_role_policy   = data.aws_iam_policy_document.pod_identity_trust.json
  permissions_boundary = local.boundary_arn

  tags = { Name = "${local.name_prefix}-eso-role" }
}

resource "aws_iam_role_policy" "eso" {
  name   = "eso-read-secrets"
  role   = aws_iam_role.eso.id
  policy = data.aws_iam_policy_document.eso.json
}

resource "aws_eks_pod_identity_association" "eso" {
  cluster_name    = module.eks.cluster_name
  namespace       = "external-secrets"
  service_account = "external-secrets"
  role_arn        = aws_iam_role.eso.arn
}

output "eso_role_arn" {
  description = "external-secrets/external-secrets SA 의 역할 — ClusterSecretStore 가 auth 없이 이 역할로 호출"
  value       = aws_iam_role.eso.arn
}
