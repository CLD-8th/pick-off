## main.tf
# ECR Repository / ECR Lifecycle Policy
# GitHub Actions OIDC IAM Role - ECR 이미지 Push 권한

data "aws_caller_identity" "current" {}

# GitHub OIDC 공급자 참조 - 기존 생성
data "aws_iam_openid_connect_provider" "github" {
  url = "https://token.actions.githubusercontent.com"
}

locals {
  account_id          = data.aws_caller_identity.current.account_id
  boundary_arn        = "arn:aws:iam::${local.account_id}:policy/<permissions_boundary>"
  ecr_repository_name = "${var.team_name}/${var.app_name}"
}

# 1. ECR Repository (이미지 태그 변경 불가, AES-256 암호화)
resource "aws_ecr_repository" "app" {
  name                 = local.ecr_repository_name
  image_tag_mutability = "IMMUTABLE" # 이미지 태그 변경 불가

  encryption_configuration {
    encryption_type = "AES256" # AES-256 암호화
  }

  image_scanning_configuration {
    scan_on_push = true
  }

  tags = {
    Name = local.ecr_repository_name
  }
}

# 2. ECR Lifecycle Policy (수명 주기 규칙)
resource "aws_ecr_lifecycle_policy" "app" {
  repository = aws_ecr_repository.app.name

  policy = jsonencode({
    rules = [
      {
        rulePriority = 1
        description  = "Remove untagged images after 1 day"
        selection = {
          tagStatus   = "untagged"
          countType   = "sinceImagePushed"
          countUnit   = "days"
          countNumber = 1
        }
        action = {
          type = "expire"
        }
      },
      {
        rulePriority = 2
        description  = "Keep only the last 10 images"
        selection = {
          tagStatus   = "any"
          countType   = "imageCountMoreThan"
          countNumber = 10
        }
        action = {
          type = "expire"
        }
      }
    ]
  })
}

# 3. GitHub Actions OIDC IAM Role - ECR 이미지 Push 권한
# 신뢰 정책
data "aws_iam_policy_document" "gha_ecr_trust" {
  statement {
    sid     = "GitHubActionsECRAssumeRole"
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

    condition {
      test     = "StringLike"
      variable = "token.actions.githubusercontent.com:sub"
      values = [
        "repo:${var.github_owner_name}@${var.github_owner_id}/${var.app_repo_name}@${var.app_repo_id}:ref:refs/heads/main"
      ]
    }
  }
}

# IAM 역할 생성
resource "aws_iam_role" "gha_ecr_push" {
  name                 = "${var.team_name}-${var.environment}-gha-ecr-push"
  description          = "GitHub Actions role for pushing container images to ECR"
  assume_role_policy   = data.aws_iam_policy_document.gha_ecr_trust.json
  permissions_boundary = local.boundary_arn
  max_session_duration = 3600

  tags = {
    Name = "${var.team_name}-${var.environment}-gha-ecr-push"
  }
}

# ECR Push 권한 정책 (인증 토큰 획득 / 이미지 푸시)
data "aws_iam_policy_document" "ecr_push_permissions" {
  statement {
    sid    = "EcrLogin"
    effect = "Allow"
    actions = [
      "ecr:GetAuthorizationToken"
    ]
    resources = ["*"]
  }

  statement {
    sid    = "ECRPushRepo"
    effect = "Allow"
    actions = [
      "ecr:GetDownloadUrlForLayer",
      "ecr:BatchGetImage",
      "ecr:BatchCheckLayerAvailability",
      "ecr:PutImage",
      "ecr:InitiateLayerUpload",
      "ecr:UploadLayerPart",
      "ecr:DescribeImages",
      "ecr:CompleteLayerUpload"
    ]
    resources = [aws_ecr_repository.app.arn]
  }
}

# IAM 역할에 권한 정책 연결
resource "aws_iam_role_policy" "gha_ecr_push" {
  name   = "${var.team_name}-${var.environment}-gha-ecr-push-image-push"
  role   = aws_iam_role.gha_ecr_push.id
  policy = data.aws_iam_policy_document.ecr_push_permissions.json
}