variable "name" { type = string }
variable "db_class" { type = string }
variable "subnets" { type = list(string) }
variable "security_group" { type = string }
variable "storage_gib" { type = number }
variable "backups" { type = number }
variable "password_revision" { type = number }
variable "final_snapshot" { type = string }
variable "master_password" {
  type      = string
  ephemeral = true
  sensitive = true
}
resource "aws_db_subnet_group" "main" {
  name       = var.name
  subnet_ids = var.subnets
}
resource "aws_db_parameter_group" "tls" {
  name_prefix = "${var.name}-"
  family      = "postgres17"
  parameter {
    name         = "rds.force_ssl"
    value        = "1"
    apply_method = "pending-reboot"
  }
}
resource "aws_db_instance" "ledger" {
  identifier                = var.name
  engine                    = "postgres"
  engine_version            = "17"
  instance_class            = var.db_class
  allocated_storage         = var.storage_gib
  storage_type              = "gp3"
  storage_encrypted         = true
  db_name                   = "ledgerlog"
  username                  = "ledgerlog_owner"
  password_wo               = var.master_password
  password_wo_version       = var.password_revision
  publicly_accessible       = false
  multi_az                  = false
  db_subnet_group_name      = aws_db_subnet_group.main.name
  vpc_security_group_ids    = [var.security_group]
  parameter_group_name      = aws_db_parameter_group.tls.name
  backup_retention_period   = var.backups
  deletion_protection       = true
  skip_final_snapshot       = false
  final_snapshot_identifier = var.final_snapshot
  copy_tags_to_snapshot     = true
}
output "address" { value = aws_db_instance.ledger.address }
