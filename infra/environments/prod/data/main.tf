module "rds_mysql" {
  source = "../../../modules/rds-mysql"

  name              = "${local.name_prefix}-mysql"
  subnet_ids        = local.network.isolated_subnet_ids
  security_group_id = local.network.db_sg_id

  db_name               = var.mysql_db_name
  username              = var.mysql_username
  engine_version        = var.mysql_engine_version
  instance_class        = var.mysql_instance_class
  allocated_storage     = var.mysql_allocated_storage
  max_allocated_storage = var.mysql_max_allocated_storage
  storage_type          = var.mysql_storage_type

  backup_retention_period   = var.mysql_backup_retention_period
  deletion_protection       = var.mysql_deletion_protection
  final_snapshot_identifier = var.mysql_final_snapshot_identifier
}

module "elasticache_valkey" {
  source = "../../../modules/elasticache-valkey"

  name              = "${local.name_prefix}-valkey"
  subnet_ids        = local.network.isolated_subnet_ids
  security_group_id = local.network.cache_sg_id
  node_type         = var.valkey_node_type
}

# 로그와 지표의 보관 기한은 각 워크로드의 Compactor에서 관리한다.
module "observability_s3" {
  source = "../../../modules/s3"

  name = "${var.team_name}-observability-${var.observability_bucket_date}"
}
