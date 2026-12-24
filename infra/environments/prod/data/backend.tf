terraform {
  backend "s3" {
    bucket       = "<tfstate_bucket>"
    key          = "prod/data/terraform.tfstate"
    region       = "ap-northeast-2"
    encrypt      = true
    use_lockfile = true
  }
}
