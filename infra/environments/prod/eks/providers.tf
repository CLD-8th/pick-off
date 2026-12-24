provider "aws" {
  region = var.region

  default_tags {
    tags = {
      Team        = var.team_number # 31 ~ 35
      Project     = var.project     # <project-name>
      Environment = var.environment # prod
      Owner       = var.owner       # 이 루트의 담당 팀원
      ManagedBy   = "terraform"
    }
  }
}
