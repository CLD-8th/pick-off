# 일반 경보 전달 인프라 구성
resource "aws_sns_topic" "alert" {
  name = "${var.name_prefix}-alert"
  tags = {
    Name  = "${var.name_prefix}-alert"
    Owner = var.owner
  }
}

# 비상 경보 전달 인프라 구성 (이메일)
resource "aws_sns_topic" "emergency" {
  name = "${var.name_prefix}-alert-emergency"
  tags = {
    Name  = "${var.name_prefix}-alert-emergency"
    Owner = var.owner
  }
}

# 일반 SNS Topic 접근 권한
resource "aws_sns_topic_policy" "alert" {
  arn = aws_sns_topic.alert.arn

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid    = "AllowCloudWatchAlarmsToPublish"
        Effect = "Allow"
        Principal = {
          Service = "cloudwatch.amazonaws.com"
        }
        Action   = "sns:Publish"
        Resource = aws_sns_topic.alert.arn

        Condition = {
          ArnLike = {
            "aws:SourceArn" = "arn:${var.partition}:cloudwatch:${var.region}:${var.account_id}:alarm:${var.name_prefix}-alert-*"
          }
          StringEquals = {
            "aws:SourceAccount" = var.account_id
          }
        }
      }
    ]
  })
}

# 비상 SNS Topic 접근 권한
resource "aws_sns_topic_policy" "emergency" {
  arn = aws_sns_topic.emergency.arn

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid    = "AllowNotificationLambdaAlarmToPublish"
        Effect = "Allow"
        Principal = {
          Service = "cloudwatch.amazonaws.com"
        }
        Action   = "sns:Publish"
        Resource = aws_sns_topic.emergency.arn

        Condition = {
          ArnEquals = {
            "aws:SourceArn" = "arn:${var.partition}:cloudwatch:${var.region}:${var.account_id}:alarm:${var.name_prefix}-alert-notification-errors"
          }
          StringEquals = {
            "aws:SourceAccount" = var.account_id
          }
        }
      }
    ]
  })
}

# ==================================================
# SNS Subscription - Alert Lambda
# ==================================================

resource "aws_sns_topic_subscription" "alert" {
  topic_arn = aws_sns_topic.alert.arn
  protocol  = "lambda"
  endpoint  = aws_lambda_function.alert.arn

  depends_on = [aws_lambda_permission.sns]
}

# ==================================================
# SNS Subscription - Emergency Emails
# ==================================================

resource "aws_sns_topic_subscription" "emergency_email" {
  for_each = nonsensitive(toset(keys(var.emergency_emails)))

  topic_arn = aws_sns_topic.emergency.arn
  protocol  = "email"
  endpoint  = var.emergency_emails[each.key]

  depends_on = [aws_sns_topic_policy.emergency]
}
