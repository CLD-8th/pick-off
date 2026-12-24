data "aws_iam_policy_document" "big_match_app_trust" {
  statement {
    actions = ["sts:AssumeRole", "sts:TagSession"]
    principals {
      type        = "Service"
      identifiers = ["pods.eks.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "big_match_app" {
  name                 = "${var.name_prefix}-big-match-app"
  assume_role_policy   = data.aws_iam_policy_document.big_match_app_trust.json
  permissions_boundary = var.permissions_boundary_arn
}

data "aws_iam_policy_document" "big_match_app" {
  statement {
    sid     = "ManageAppSchedules"
    actions = ["scheduler:CreateSchedule", "scheduler:GetSchedule", "scheduler:DeleteSchedule"]
    resources = [
      "arn:${var.partition}:scheduler:${var.region}:${var.account_id}:schedule/${aws_scheduler_schedule_group.switch.name}/pickoff-f*-r*-*"
    ]
  }

  statement {
    sid       = "PassSchedulerExecutionRole"
    actions   = ["iam:PassRole"]
    resources = [aws_iam_role.scheduler.arn]
    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = ["scheduler.amazonaws.com"]
    }
  }

  statement {
    sid       = "PublishAppReservation"
    actions   = ["dynamodb:GetItem", "dynamodb:UpdateItem"]
    resources = [aws_dynamodb_table.switch.arn]
    condition {
      test     = "ForAllValues:StringEquals"
      variable = "dynamodb:LeadingKeys"
      values   = ["big-match-reservations"]
    }
    condition {
      test     = "Null"
      variable = "dynamodb:LeadingKeys"
      values   = ["false"]
    }
  }
}

resource "aws_iam_role_policy" "big_match_app" {
  name   = "publish-big-match-reservations"
  role   = aws_iam_role.big_match_app.name
  policy = data.aws_iam_policy_document.big_match_app.json
}

resource "aws_eks_pod_identity_association" "big_match_app" {
  cluster_name    = var.big_match_app.cluster_name
  namespace       = var.big_match_app.namespace
  service_account = var.big_match_app.service_account
  role_arn        = aws_iam_role.big_match_app.arn
  depends_on      = [aws_iam_role_policy.big_match_app]
}
