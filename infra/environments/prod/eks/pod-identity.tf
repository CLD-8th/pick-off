# EKS Pod Identity의 공통 신뢰 정책
data "aws_iam_policy_document" "pod_identity_trust" {
  statement {
    sid     = "AllowEksPodIdentity"
    effect  = "Allow"
    actions = ["sts:AssumeRole", "sts:TagSession"]

    principals {
      type        = "Service"
      identifiers = ["pods.eks.amazonaws.com"]
    }
  }
}

# AWS Load Balancer Controller 역할
resource "aws_iam_role" "alb_controller" {
  name                 = "${local.name_prefix}-alb-controller-role"
  assume_role_policy   = data.aws_iam_policy_document.pod_identity_trust.json
  permissions_boundary = local.boundary_arn

  tags = { Name = "${local.name_prefix}-alb-controller-role" }
}

resource "aws_iam_role_policy_attachment" "alb_controller" {
  role       = aws_iam_role.alb_controller.name
  policy_arn = data.aws_iam_policy.alb_controller.arn
}

resource "aws_eks_pod_identity_association" "alb_controller" {
  cluster_name    = module.eks.cluster_name
  namespace       = "kube-system"
  service_account = "aws-load-balancer-controller"
  role_arn        = aws_iam_role.alb_controller.arn
}

# EBS CSI 드라이버 역할
# ServiceAccount 연결은 main.tf의 aws-ebs-csi-driver 애드온에서 설정
resource "aws_iam_role" "ebs_csi" {
  name                 = "${local.name_prefix}-ebs-csi-role"
  assume_role_policy   = data.aws_iam_policy_document.pod_identity_trust.json
  permissions_boundary = local.boundary_arn

  tags = { Name = "${local.name_prefix}-ebs-csi-role" }
}

resource "aws_iam_role_policy_attachment" "ebs_csi" {
  role       = aws_iam_role.ebs_csi.name
  policy_arn = "arn:aws:iam::aws:policy/AmazonEBSCSIDriverPolicyV2"
}

# monitoring ServiceAccount마다 담당 S3 경로와 오브젝트 작업을 지정한다.
locals {
  observability_namespace = "monitoring"
  s3_read_actions         = ["s3:GetObject"]
  s3_read_write_actions = concat(local.s3_read_actions, [
    "s3:PutObject",
    "s3:AbortMultipartUpload",
    "s3:ListMultipartUploadParts",
  ])
  s3_read_write_delete_actions = concat(local.s3_read_write_actions, ["s3:DeleteObject"])

  observability_service_accounts = {
    loki                             = { prefix = "logs", actions = local.s3_read_write_delete_actions }
    kube-prometheus-stack-prometheus = { prefix = "metrics", actions = local.s3_read_write_actions }
    thanos-store-gateway             = { prefix = "metrics", actions = local.s3_read_actions }
    thanos-compactor                 = { prefix = "metrics", actions = local.s3_read_write_delete_actions }
  }
}

data "aws_iam_policy_document" "observability" {
  for_each = local.observability_service_accounts

  statement {
    sid       = "ListOwnPrefix"
    actions   = ["s3:ListBucket"]
    resources = [local.db.observability_bucket_arn]

    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["${each.value.prefix}/*"]
    }
  }

  statement {
    sid       = "AccessOwnObjects"
    actions   = each.value.actions
    resources = ["${local.db.observability_bucket_arn}/${each.value.prefix}/*"]
  }
}

resource "aws_iam_role" "observability" {
  for_each = local.observability_service_accounts

  name                 = "${local.name_prefix}-pod-${each.key}"
  assume_role_policy   = data.aws_iam_policy_document.pod_identity_trust.json
  permissions_boundary = local.boundary_arn

  tags = { Name = "${local.name_prefix}-pod-${each.key}" }
}

resource "aws_iam_role_policy" "observability" {
  for_each = local.observability_service_accounts

  name   = "${aws_iam_role.observability[each.key].name}-s3-${each.value.prefix}"
  role   = aws_iam_role.observability[each.key].id
  policy = data.aws_iam_policy_document.observability[each.key].json
}

resource "aws_eks_pod_identity_association" "observability" {
  for_each = local.observability_service_accounts

  cluster_name    = module.eks.cluster_name
  namespace       = local.observability_namespace
  service_account = each.key
  role_arn        = aws_iam_role.observability[each.key].arn

  depends_on = [aws_iam_role_policy.observability]
}
