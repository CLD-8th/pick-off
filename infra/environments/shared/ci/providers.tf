provider "aws" {
  region = var.region

  default_tags {
    tags = {
      Owner       = var.owner
      Team        = var.team_number
      Environment = "shared"
      Project     = var.project
      ManagedBy   = "terraform"
    }
  }
}
