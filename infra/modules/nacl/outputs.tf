## outputs.tf
# Output 정의

output "nacl_id" {
  description = "NACL ID"
  value       = aws_network_acl.this.id
}