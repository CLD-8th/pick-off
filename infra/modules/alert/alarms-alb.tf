# ==================================================
# CloudWatch Alarm - EKS HealthyHostCount - 타겟 그룹 연속 2회 비정상
# ==================================================

resource "aws_cloudwatch_metric_alarm" "eks_unhealthy" {
  alarm_name        = "${var.name_prefix}-alert-eks-unhealthy"
  alarm_description = "EKS 대상 그룹 내 정상 대상 없음"

  namespace   = "AWS/ApplicationELB"
  metric_name = "HealthyHostCount"
  statistic   = "Maximum" # 평가 구간에 기록된 정상 대상 수 중 최댓값을 사용

  # 측정값과 임계값을 어떤 방식으로 비교할 것인지 지정
  comparison_operator = "LessThanThreshold" # 측정값이 임계값보다 작으면 조건 위반
  threshold           = 1                   # 비교할 기준값을 1로 지정

  period              = 60 # 60초 동안
  evaluation_periods  = 2  # 최근 2개의 평가 구간
  datapoints_to_alarm = 2  # 2개의 평가 구간 모두 임계값을 위반하면 경보 발생

  # 지표 누락 시 처리 (지표가 수집되지 않았을 때 해당 구간을 어떻게 처리할 것인지 결정하는 설정)
  treat_missing_data = "breaching" # 임계값 위반으로 간주

  # 감시 대상
  dimensions = {
    LoadBalancer = var.load_balancer_arn_suffix
    TargetGroup  = var.eks_target_group_arn_suffix
  }

  alarm_actions = [aws_sns_topic.alert.arn]
  ok_actions    = [aws_sns_topic.alert.arn]

  tags = {
    Name  = "${var.name_prefix}-alert-eks-unhealthy"
    Owner = var.owner
  }

  # SNS Topic Policy가 구성된 이후에 생성
  depends_on = [aws_sns_topic_policy.alert]
}

# ==================================================
# CloudWatch Alarm - Target 5XX Error Rate - 2분간 오류율이 5% 이상
# ==================================================

resource "aws_cloudwatch_metric_alarm" "target_5xx" {

  # 반복 사용을 피하기 위한 for_each
  for_each = {
    onprem = var.onprem_target_group_arn_suffix
    eks    = var.eks_target_group_arn_suffix
  }

  alarm_name        = "${var.name_prefix}-alert-${each.key}-target-5xx"
  alarm_description = "${each.key} 대상 그룹의 5XX 오류율 5% 이상"

  comparison_operator = "GreaterThanOrEqualToThreshold"
  threshold           = 5 # 5% 이상일 때

  evaluation_periods  = 1 # 최근 1회
  datapoints_to_alarm = 1 # 1회 발생 시 경보

  treat_missing_data = "notBreaching" # 임계값을 위반하지 않은 것으로 간주

  # Target 5XX 발생 횟수
  metric_query {
    id          = "errors" # 2분간 5XX 오류 횟수 조회
    return_data = false

    metric {
      namespace   = "AWS/ApplicationELB"
      metric_name = "HTTPCode_Target_5XX_Count"
      period      = 120
      stat        = "Sum"

      dimensions = {
        LoadBalancer = var.load_balancer_arn_suffix
        TargetGroup  = each.value
      }
    }
  }

  # 대상 그룹별 전체 요청 횟수
  metric_query {
    id          = "requests" # 2분간 전체 요청 횟수 조회
    return_data = false

    metric {
      namespace   = "AWS/ApplicationELB"
      metric_name = "RequestCount"
      period      = 120
      stat        = "Sum"

      dimensions = {
        LoadBalancer = var.load_balancer_arn_suffix
        TargetGroup  = each.value
      }
    }
  }

  # 5XX 오류율 계산
  metric_query {
    id          = "error_rate"
    expression  = "IF(requests > 0, errors / requests * 100, 0)" # 요청 수가 0일때는 결과값을 0
    label       = "Target 5XX Error Rate"
    return_data = true
  }

  alarm_actions = [aws_sns_topic.alert.arn] # 장애 발생 알림
  ok_actions    = [aws_sns_topic.alert.arn] # 정상 복구 알림

  tags = {
    Name  = "${var.name_prefix}-alert-${each.key}-target-5xx"
    Owner = var.owner
  }

  depends_on = [aws_sns_topic_policy.alert]
}

# ==================================================
# CloudWatch Alarm - ELB 5XX Error Rate - ALB 자체에서 생성한 HTTP 5XX 오류의 발생 횟수
# ==================================================

resource "aws_cloudwatch_metric_alarm" "elb_5xx" {
  alarm_name        = "${var.name_prefix}-alert-elb-5xx"
  alarm_description = "ALB 자체의 5XX 오류율 5% 이상"

  comparison_operator = "GreaterThanOrEqualToThreshold"
  threshold           = 5

  evaluation_periods  = 1
  datapoints_to_alarm = 1

  treat_missing_data = "notBreaching"

  # ALB 자체에서 생성한 5XX 오류 횟수
  metric_query {
    id          = "errors"
    return_data = false

    metric {
      namespace   = "AWS/ApplicationELB"
      metric_name = "HTTPCode_ELB_5XX_Count"
      period      = 120
      stat        = "Sum"

      dimensions = {
        LoadBalancer = var.load_balancer_arn_suffix
      }
    }
  }

  # ALB 전체 요청 횟수
  metric_query {
    id          = "requests"
    return_data = false

    metric {
      namespace   = "AWS/ApplicationELB"
      metric_name = "RequestCount"
      period      = 120
      stat        = "Sum"

      dimensions = {
        LoadBalancer = var.load_balancer_arn_suffix
      }
    }
  }

  # ELB 5XX 근사 오류율 계산
  metric_query {
    id          = "error_rate"
    expression  = "100 * errors / MAX([requests, errors])"
    label       = "ELB 5XX Estimated Error Rate"
    return_data = true
  }

  alarm_actions = [aws_sns_topic.alert.arn]
  ok_actions    = [aws_sns_topic.alert.arn]

  tags = {
    Name  = "${var.name_prefix}-alert-elb-5xx"
    Owner = var.owner
  }

  depends_on = [aws_sns_topic_policy.alert]
}
