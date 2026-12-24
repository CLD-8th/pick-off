## outputs.tf
# Output 정의

output "admin_sg_id" {
  value = aws_security_group.this["admin"].id
}

output "db_sg_id" {
  value = aws_security_group.this["db"].id
}

output "cache_sg_id" {
  value = aws_security_group.this["cache"].id
}
