## outputs.tf
# Output 정의

output "vpc_id" {
  value = module.network.vpc_id
}

output "vpc_cidr" {
  value = module.network.vpc_cidr
}

output "azs" {
  value = module.network.azs
}

output "public_subnet_ids" {
  value = module.network.public_subnet_ids
}

output "private_subnet_ids" {
  value = module.network.private_subnet_ids
}

output "isolated_subnet_ids" {
  value = module.network.isolated_subnet_ids
}

output "public_route_table_ids" {
  value = module.network.public_route_table_ids
}

output "private_route_table_ids" {
  value = module.network.private_route_table_ids
}

output "isolated_route_table_ids" {
  value = module.network.isolated_route_table_ids
}

output "nat_enabled" {
  value = module.network.nat_enabled
}

output "admin_sg_id" {
  value = module.security.admin_sg_id
}

output "db_sg_id" {
  value = module.security.db_sg_id
}

output "cache_sg_id" {
  value = module.security.cache_sg_id
}
