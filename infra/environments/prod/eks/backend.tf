# 이미 만들어진 S3 버킷에 Terraform 상태 파일(terraform.tfstate)을 저장하도록 설정하는 코드
terraform {
  backend "s3" {
    bucket       = "<tfstate_bucket>"
    key          = "prod/eks/terraform.tfstate"
    region       = "ap-northeast-2"
    encrypt      = true
    use_lockfile = true
  }
}
