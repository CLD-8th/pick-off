data "aws_caller_identity" "current" {}

# GitHub OIDC 공급자 — 계정에 하나 · GitHub Actions와 AWS 통합 주제에서 담당자가 생성
data "aws_iam_openid_connect_provider" "github" {
  url = "https://token.actions.githubusercontent.com"
}

locals {
  account_id   = data.aws_caller_identity.current.account_id
  boundary_arn = "arn:aws:iam::${local.account_id}:policy/<permissions_boundary>"
  repo         = "project3-team02-pickoff-infra"
  switch_name  = "${var.team_name}-${var.environment}-switch"
  alert_name   = "${var.team_name}-${var.environment}-alert"
}

# 신뢰 정책:  pickoff-infra 의 pull_request 이벤트만 (main · 다른 저장소 · 포크는 거부)
data "aws_iam_policy_document" "trust" {
  statement {
    sid     = "GitHubPullRequestOnly"
    effect  = "Allow"
    actions = ["sts:AssumeRoleWithWebIdentity"]

    principals {
      type        = "Federated"
      identifiers = [data.aws_iam_openid_connect_provider.github.arn]
    }

    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:aud"
      values   = ["sts.amazonaws.com"]
    }

    # sub 두 형식 — 숫자 ID 가 들어간 새 형식 · 이름만 있는 예전 형식
    condition {
      test     = "StringLike"
      variable = "token.actions.githubusercontent.com:sub"
      values = [
        "repo:${var.github_id}@${var.github_owner_id}/${local.repo}@*:pull_request",
        "repo:${var.github_id}/${local.repo}:pull_request",
      ]
    }
  }
}

resource "aws_iam_role" "tfplan" {
  name                 = "${var.team_name}-${var.environment}-gha-tfplan-role"
  description          = "GitHub Actions terraform plan - ${var.github_id}/${local.repo} pull_request"
  assume_role_policy   = data.aws_iam_policy_document.trust.json
  permissions_boundary = local.boundary_arn
  max_session_duration = 3600

  tags = { Name = "${var.team_name}-${var.environment}-gha-tfplan-role" }
}

# PR Plan에서 state와 각 루트의 AWS 리소스를 조회하는 권한
data "aws_iam_policy_document" "tfplan" {
  statement {
    sid       = "StateList"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = ["arn:aws:s3:::${var.state_bucket}"]
  }

  statement {
    sid       = "StateRead"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["arn:aws:s3:::${var.state_bucket}/prod/*"]
  }

  statement {
    sid    = "RefreshNetworkRoot"
    effect = "Allow"
    actions = [
      # 1. 네트워킹 및 ALB 관련 (network, dns)
      "ec2:Describe*",
      "elasticloadbalancing:Describe*",

      # 2. 컨테이너 및 쿠버네티스 (eks, foundation, ecr)
      "eks:Describe*",
      "eks:List*",
      "ecr:Describe*",
      "ecr:Get*",
      "ecr:List*",

      # 3. DNS 및 인증서 (dns 루트의 Route53, ACM 연동)
      "route53:Get*",
      "route53:List*",
      "route53:GetHealthCheck",
      "route53:GetHostedZone",
      "acm:Describe*",
      "acm:List*",

      # 4. 데이터베이스 (data 루트)
      "rds:Describe*",
      "rds:ListTagsForResource",
      "elasticache:Describe*",
      "elasticache:ListTagsForResource",

      # 5. 스토리지 및 CDN (dns 루트의 S3, CloudFront)
      "s3:GetBucket*",
      "s3:ListBucket",
      "s3:GetAccelerateConfiguration",
      "s3:GetLifecycleConfiguration",
      "s3:GetBucketPolicy",
      "s3:GetReplicationConfiguration",
      "s3:GetEncryptionConfiguration",
      "cloudfront:GetOriginAccessControl",
      "cloudfront:GetDistribution",
      "cloudfront:ListTagsForResource",

      # 6. IAM 참조 및 조회용 (eks Pod Identity, 정책 버전 등)
      "iam:GetRole",
      "iam:GetPolicy",
      "iam:GetPolicyVersion",
      "iam:ListRoles",
      "iam:ListPolicies",
      "iam:ListRolePolicies",
      "iam:GetRolePolicy",
      "iam:ListAttachedRolePolicies",
      "iam:ListOpenIDConnectProviders",
      "iam:GetOpenIDConnectProvider",
      "iam:GetInstanceProfile",

      # 7. SSM 상태 조회용
      "ssm:GetParameter",
      "ssm:GetParameters"

    ]
    resources = ["*"]
  }

  statement {
    sid    = "HybridAlarmRead"
    effect = "Allow"
    actions = [
      "cloudwatch:DescribeAlarms",
      "cloudwatch:ListTagsForResource",
    ]
    resources = ["arn:aws:cloudwatch:${var.region}:${local.account_id}:alarm:${var.team_name}-${var.environment}-onprem-*",
    "arn:aws:cloudwatch:${var.region}:${local.account_id}:alarm:${local.alert_name}-*", ]
  }

  # CloudWatch 대시보드 ARN에는 리전 값이 없다.
  statement {
    sid       = "DashboardRead"
    effect    = "Allow"
    actions   = ["cloudwatch:GetDashboard"]
    resources = ["arn:aws:cloudwatch::${local.account_id}:dashboard/${var.team_name}-${var.environment}-dashboard"]
  }

  statement {
    sid    = "HybridTopicRead"
    effect = "Allow"
    actions = [
      "sns:GetTopicAttributes",
      "sns:GetSubscriptionAttributes",
      "sns:ListSubscriptionsByTopic",
      "sns:ListTagsForResource",
    ]
    resources = ["arn:aws:sns:${var.region}:${local.account_id}:${local.switch_name}",
      "arn:aws:sns:${var.region}:${local.account_id}:${local.alert_name}",
    "arn:aws:sns:${var.region}:${local.account_id}:${local.alert_name}-emergency", ]
  }

  # DescribeLogGroups는 리소스 ARN 범위를 지원하지 않아 리전으로 제한한다.
  statement {
    sid       = "HybridLogGroupLookup"
    effect    = "Allow"
    actions   = ["logs:DescribeLogGroups"]
    resources = ["*"]

    condition {
      test     = "StringEquals"
      variable = "aws:RequestedRegion"
      values   = [var.region]
    }
  }

  statement {
    sid     = "HybridLogGroupTagRead"
    effect  = "Allow"
    actions = ["logs:ListTagsForResource"]
    resources = [
      "arn:aws:logs:${var.region}:${local.account_id}:log-group:/aws/lambda/${local.switch_name}",
      "arn:aws:logs:${var.region}:${local.account_id}:log-group:/aws/lambda/${local.switch_name}-slack-notify",
      "arn:aws:logs:${var.region}:${local.account_id}:log-group:/aws/lambda/${local.alert_name}",
    ]
  }

  statement {
    sid    = "HybridSwitchStateRead"
    effect = "Allow"
    actions = [
      "dynamodb:DescribeTable",
      "dynamodb:DescribeTimeToLive",
      "dynamodb:DescribeContinuousBackups",
      "dynamodb:ListTagsOfResource",
    ]
    resources = ["arn:aws:dynamodb:${var.region}:${local.account_id}:table/${local.switch_name}-state"]
  }

  statement {
    sid    = "HybridFunctionRead"
    effect = "Allow"
    actions = [
      "lambda:GetFunction",
      "lambda:GetFunctionCodeSigningConfig",
      "lambda:GetPolicy",
      "lambda:ListTags",
      "lambda:ListVersionsByFunction",
    ]
    resources = [
      "arn:aws:lambda:${var.region}:${local.account_id}:function:${local.switch_name}",
      "arn:aws:lambda:${var.region}:${local.account_id}:function:${local.switch_name}-slack-notify",
      "arn:aws:lambda:${var.region}:${local.account_id}:function:${local.alert_name}",
    ]
  }

  statement {
    sid    = "HybridScheduleRead"
    effect = "Allow"
    actions = [
      "scheduler:GetScheduleGroup",
      "scheduler:GetSchedule",
      "scheduler:ListTagsForResource",
    ]
    resources = [
      "arn:aws:scheduler:${var.region}:${local.account_id}:schedule-group/${local.switch_name}",
      "arn:aws:scheduler:${var.region}:${local.account_id}:schedule/${local.switch_name}/${local.switch_name}-reconcile",
      "arn:aws:scheduler:${var.region}:${local.account_id}:schedule-group/${local.alert_name}",
      "arn:aws:scheduler:${var.region}:${local.account_id}:schedule/${local.alert_name}/${local.alert_name}-heartbeat",
    ]
  }

  # Secrets Manager Secret 조회
  statement {
    sid    = "ReadTeamSecretsMetadata"
    effect = "Allow"
    actions = [
      "secretsmanager:DescribeSecret",
      "secretsmanager:GetResourcePolicy",
    ]
    resources = [
      "arn:aws:secretsmanager:${var.region}:${local.account_id}:secret:${var.team_name}/${var.environment}/*",
    ]
  }

  # Karpenter 중단 알림 큐 · EventBridge 규칙 조회
  statement {
    sid    = "KarpenterInterruptionRead"
    effect = "Allow"
    actions = [
      "sqs:GetQueueAttributes",
      "sqs:GetQueueUrl",
      "sqs:ListQueueTags",
      "events:DescribeRule",
      "events:ListTargetsByRule",
      "events:ListTagsForResource",
    ]
    resources = [
      "arn:aws:sqs:${var.region}:${local.account_id}:${var.team_name}-${var.environment}-karpenter",
      # 규칙 이름은 karpenter.tf의 rule_name_prefix + 이벤트 이름 + 무작위 문자열
      "arn:aws:events:${var.region}:${local.account_id}:rule/${var.team_name}-${var.environment}-kp-*",
    ]
  }
}

resource "aws_iam_role_policy" "tfplan" {
  name   = "terraform-plan-readonly"
  role   = aws_iam_role.tfplan.id
  policy = data.aws_iam_policy_document.tfplan.json
}