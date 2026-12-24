terraform {
  backend "s3" {
    bucket       = "<tfstate_bucket>"
    key          = "prod/hybrid/terraform.tfstate"
    region       = "ap-northeast-2"
    encrypt      = true
    use_lockfile = true
  }
}
