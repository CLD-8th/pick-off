# ==================================================
# IAM Role - Alert Lambda
# ==================================================

resource "aws_iam_role" "lambda" {
  name                 = "${var.name_prefix}-lambda-alert"
  permissions_boundary = var.permissions_boundary_arn
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect = "Allow"
        Action = "sts:AssumeRole"

        Principal = {
          Service = "lambda.amazonaws.com"
        }
      }
    ]
  })

  tags = {
    Name  = "${var.name_prefix}-lambda-alert"
    Owner = var.owner
  }
}

# ==================================================
# IAM Policy - Alert Lambda
# ==================================================

resource "aws_iam_role_policy" "lambda" {
  name = "${var.name_prefix}-lambda-alert-policy"
  role = aws_iam_role.lambda.name

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid      = "ReadSlackWebhookSecret"
        Effect   = "Allow"
        Action   = "secretsmanager:GetSecretValue"
        Resource = var.slack_alerts_secret_arn
      },
      {
        Sid    = "WriteLambdaLogs"
        Effect = "Allow"

        Action = [
          "logs:CreateLogStream",
          "logs:PutLogEvents"
        ]

        Resource = "${aws_cloudwatch_log_group.alert.arn}:log-stream:*"
      }
    ]
  })
}

# ==================================================
# IAM Role - Heartbeat Scheduler
# ==================================================

resource "aws_iam_role" "scheduler" {
  name                 = "${var.name_prefix}-scheduler-alert"
  permissions_boundary = var.permissions_boundary_arn

  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect = "Allow"
        Action = "sts:AssumeRole"

        Principal = {
          Service = "scheduler.amazonaws.com"
        }

        Condition = {
          StringEquals = {
            "aws:SourceAccount" = var.account_id
          }

          ArnEquals = {
            "aws:SourceArn" = aws_scheduler_schedule_group.alert.arn
          }
        }
      }
    ]
  })

  tags = {
    Name  = "${var.name_prefix}-scheduler-alert"
    Owner = var.owner
  }
}

# ==================================================
# IAM Policy - Heartbeat Scheduler
# ==================================================

resource "aws_iam_role_policy" "scheduler" {
  name = "${var.name_prefix}-scheduler-alert-publish"
  role = aws_iam_role.scheduler.name

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid      = "PublishHeartbeat"
        Effect   = "Allow"
        Action   = "sns:Publish"
        Resource = aws_sns_topic.alert.arn
      }
    ]
  })
}