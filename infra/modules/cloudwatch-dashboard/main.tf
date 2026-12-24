locals {
  rds_charts = [
    {
      title   = "RDS CPU 사용률"
      metrics = ["CPUUtilization"]
    },
    {
      title   = "RDS 연결 수"
      metrics = ["DatabaseConnections"]
    },
    {
      title   = "RDS 여유 메모리"
      metrics = ["FreeableMemory"]
    },
    {
      title   = "RDS 읽기·쓰기 지연"
      metrics = ["ReadLatency", "WriteLatency"]
    },
  ]

  valkey_charts = [
    {
      title  = "Valkey 엔진 CPU 사용률"
      metric = "EngineCPUUtilization"
      stat   = "Average"
    },
    {
      title  = "Valkey 연결 수"
      metric = "CurrConnections"
      stat   = "Average"
    },
    {
      title  = "Valkey 메모리 사용률"
      metric = "DatabaseMemoryUsagePercentage"
      stat   = "Average"
    },
    {
      title  = "Valkey 키 퇴출 수"
      metric = "Evictions"
      stat   = "Sum"
    },
    {
      title  = "Valkey 복제 지연"
      metric = "ReplicationLag"
      stat   = "Maximum"
    },
  ]

  charts = concat(
    [
      {
        title = "ALB 대상 그룹별 요청 수"
        x     = 0
        y     = 0
        width = 24
        stat  = "Sum"
        metrics = [
          ["AWS/ApplicationELB", "RequestCount", "LoadBalancer", var.load_balancer_arn_suffix, "TargetGroup", var.onprem_target_group_arn_suffix, { label = "온프레미스" }],
          ["AWS/ApplicationELB", "RequestCount", "LoadBalancer", var.load_balancer_arn_suffix, "TargetGroup", var.eks_target_group_arn_suffix, { label = "EKS" }],
        ]
      },
    ],
    [
      for index, chart in local.rds_charts : {
        title = chart.title
        x     = 0
        y     = (index + 1) * 6
        width = 12
        stat  = "Average"
        metrics = [
          for metric in chart.metrics : ["AWS/RDS", metric, "DBInstanceIdentifier", var.rds_identifier]
        ]
      }
    ],
    [
      for index, chart in local.valkey_charts : {
        title = chart.title
        x     = 12
        y     = (index + 1) * 6
        width = 12
        stat  = chart.stat
        metrics = [
          for cluster_id in var.valkey_cache_cluster_ids : ["AWS/ElastiCache", chart.metric, "CacheClusterId", cluster_id, { label = cluster_id }]
        ]
      }
    ],
  )
}

resource "aws_cloudwatch_dashboard" "main" {
  dashboard_name = var.name

  dashboard_body = jsonencode({
    widgets = [
      for chart in local.charts : {
        type   = "metric"
        x      = chart.x
        y      = chart.y
        width  = chart.width
        height = 6
        properties = {
          title   = chart.title
          region  = var.region
          view    = "timeSeries"
          period  = 60
          stat    = chart.stat
          metrics = chart.metrics
        }
      }
    ]
  })
}
