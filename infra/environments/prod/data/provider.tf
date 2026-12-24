provider "aws" {
  region = var.region

  default_tags {
    tags = {
      Team        = var.team_number
      Project     = var.project
      Environment = var.environment
      Owner       = var.owner
      ManagedBy   = "terraform"
      Component   = "data"
    }
  }
}
