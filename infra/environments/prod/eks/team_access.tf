locals {
  eks_team_access_policies = {
    viewer   = "AmazonEKSViewPolicy"
    operator = "AmazonEKSEditPolicy"
  }
}

data "aws_iam_policy_document" "eks_team_trust" {
  for_each = var.eks_team_access

  statement {
    actions = ["sts:AssumeRole"]

    principals {
      type        = "AWS"
      identifiers = sort(tolist(each.value.principal_arns))
    }
  }
}

resource "aws_iam_role" "eks_team" {
  for_each = var.eks_team_access

  name                 = "${local.name_prefix}-eks-${each.key}-role"
  assume_role_policy   = data.aws_iam_policy_document.eks_team_trust[each.key].json
  permissions_boundary = local.boundary_arn
  tags                 = local.tags
}

resource "aws_iam_role_policy" "eks_team_describe_cluster" {
  for_each = aws_iam_role.eks_team

  name = "${local.name_prefix}-eks-${each.key}-describe-cluster"
  role = each.value.name

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect   = "Allow"
      Action   = "eks:DescribeCluster"
      Resource = module.eks.cluster_arn
    }]
  })
}

resource "aws_eks_access_entry" "eks_team" {
  for_each = aws_iam_role.eks_team

  cluster_name  = module.eks.cluster_name
  principal_arn = each.value.arn
  type          = "STANDARD"
  tags          = local.tags
}

resource "aws_eks_access_policy_association" "eks_team" {
  for_each = aws_eks_access_entry.eks_team

  cluster_name  = each.value.cluster_name
  principal_arn = each.value.principal_arn
  policy_arn    = "arn:aws:eks::aws:cluster-access-policy/${local.eks_team_access_policies[each.key]}"

  access_scope {
    type       = "namespace"
    namespaces = sort(tolist(var.eks_team_access[each.key].namespaces))
  }
}
