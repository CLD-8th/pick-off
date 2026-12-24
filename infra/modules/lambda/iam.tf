resource "aws_iam_role" "lambda" {
  name                 = local.lambda_role_name
  permissions_boundary = var.permissions_boundary_arn
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Action    = "sts:AssumeRole"
      Principal = { Service = "lambda.amazonaws.com" }
    }]
  })

  tags = { Name = local.lambda_role_name }
}

resource "aws_iam_role_policy" "lambda" {
  name = "${local.lambda_role_name}-routing"
  role = aws_iam_role.lambda.name

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid      = "ModifyWeightedRule"
        Effect   = "Allow"
        Action   = "elasticloadbalancing:ModifyRule"
        Resource = var.listener_rule_arn
      },
      {
        Sid      = "ReadAlarms"
        Effect   = "Allow"
        Action   = "cloudwatch:DescribeAlarms"
        Resource = var.alarm_arns
      },
      {
        Sid      = "ReadRuleAndLatency"
        Effect   = "Allow"
        Action   = ["elasticloadbalancing:DescribeRules", "cloudwatch:GetMetricStatistics"]
        Resource = "*"
      },
      {
        Sid      = "ReadSwitchState"
        Effect   = "Allow"
        Action   = "dynamodb:GetItem"
        Resource = aws_dynamodb_table.switch.arn
        Condition = {
          "ForAllValues:StringEquals" = { "dynamodb:LeadingKeys" = ["routing", "big-match-reservations"] }
          Null                        = { "dynamodb:LeadingKeys" = "false" }
        }
      },
      {
        Sid      = "WriteRoutingState"
        Effect   = "Allow"
        Action   = "dynamodb:PutItem"
        Resource = aws_dynamodb_table.switch.arn
        Condition = {
          "ForAllValues:StringEquals" = { "dynamodb:LeadingKeys" = ["routing"] }
          Null                        = { "dynamodb:LeadingKeys" = "false" }
        }
      },
      {
        Sid      = "InvokeSlackNotifier"
        Effect   = "Allow"
        Action   = "lambda:InvokeFunction"
        Resource = aws_lambda_function.slack_notify.arn
      },
      {
        Sid      = "WriteLambdaLogs"
        Effect   = "Allow"
        Action   = ["logs:CreateLogStream", "logs:PutLogEvents"]
        Resource = "${aws_cloudwatch_log_group.switch.arn}:log-stream:*"
      },
    ]
  })
}

resource "aws_iam_role" "scheduler" {
  name                 = local.scheduler_role_name
  permissions_boundary = var.permissions_boundary_arn
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Action    = "sts:AssumeRole"
      Principal = { Service = "scheduler.amazonaws.com" }
      Condition = {
        StringEquals = { "aws:SourceAccount" = var.account_id }
        ArnEquals    = { "aws:SourceArn" = aws_scheduler_schedule_group.switch.arn }
      }
    }]
  })

  tags = { Name = local.scheduler_role_name }
}

resource "aws_iam_role_policy" "scheduler" {
  name = "${local.scheduler_role_name}-invoke"
  role = aws_iam_role.scheduler.name

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect   = "Allow"
      Action   = "lambda:InvokeFunction"
      Resource = aws_lambda_function.switch.arn
    }]
  })
}
