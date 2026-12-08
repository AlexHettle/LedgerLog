terraform {
  required_version = ">= 1.11, < 2.0"
  required_providers {
    aws = { source = "hashicorp/aws", version = "= 6.36.0" }
  }
  backend "local" {}
}

provider "aws" {
  region              = var.region
  allowed_account_ids = [var.account_id]
  default_tags {
    tags = { Project = "LedgerLog", Environment = var.name }
  }
}

module "network" {
  source      = "./modules/network"
  name        = var.name
  zones       = var.zones
  access_cidr = var.access_cidr
}

module "evidence" {
  source         = "./modules/evidence"
  bucket         = var.bucket
  retention_days = var.retention_days
}

module "database" {
  source            = "./modules/database"
  name              = var.name
  subnets           = module.network.private_subnets
  security_group    = module.network.db_group
  db_class          = var.db_class
  storage_gib       = var.storage_gib
  backups           = var.backup_days
  master_password   = var.master_password
  password_revision = var.password_revision
  final_snapshot    = var.final_snapshot
}

module "host" {
  source         = "./modules/host"
  name           = var.name
  ami            = var.ami
  instance_type  = var.instance_type
  key_name       = var.key_name
  subnet         = module.network.public_subnet
  security_group = module.network.host_group
  bucket_arn     = module.evidence.arn
}

output "db_host" { value = module.database.address }
output "bucket" { value = var.bucket }
output "region" { value = var.region }
output "host_ipv4" { value = module.host.address }
