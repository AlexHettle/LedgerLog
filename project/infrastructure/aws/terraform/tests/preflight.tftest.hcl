mock_provider "aws" {}

run "network_boundaries" {
  command = plan
  module { source = "./modules/network" }
  variables {
    name        = "fixture"
    zones       = ["us-east-1a", "us-east-1b"]
    access_cidr = "192.0.2.8/32"
  }
  assert {
    condition     = toset(keys(aws_vpc_security_group_ingress_rule.operator)) == toset(["22", "443"]) && alltrue([for r in aws_vpc_security_group_ingress_rule.operator : r.cidr_ipv4 == "192.0.2.8/32"])
    error_message = "The host must expose only the configured SSH and HTTPS ingress."
  }
  assert {
    condition     = length(aws_subnet.private) == 2 && aws_vpc_security_group_ingress_rule.db.from_port == 5432 && aws_vpc_security_group_ingress_rule.db.to_port == 5432 && aws_vpc_security_group_ingress_rule.db.cidr_ipv4 == null
    error_message = "RDS must use private subnets and security-group-based PostgreSQL ingress."
  }
}

run "deployment_wiring" {
  command = plan
  variables {
    account_id      = "000000000000"
    region          = "us-east-1"
    zones           = ["us-east-1a", "us-east-1b"]
    access_cidr     = "192.0.2.8/32"
    ami             = "ami-00000000000000000"
    key_name        = "fixture"
    bucket          = "ledgerlog-preflight-fixture"
    retention_days  = 30
    final_snapshot  = "fixture-final"
    master_password = "fixture-only-unused-credential"
  }
}

run "protected_evidence" {
  command = plan
  module { source = "./modules/evidence" }
  variables {
    bucket         = "ledgerlog-preflight-fixture"
    retention_days = 30
  }
  assert {
    condition     = aws_s3_bucket.trust.object_lock_enabled && !aws_s3_bucket.trust.force_destroy && aws_s3_bucket_versioning.trust.versioning_configuration[0].status == "Enabled"
    error_message = "Evidence needs retained, independently addressable versions."
  }
  assert {
    condition     = aws_s3_bucket_object_lock_configuration.trust.rule[0].default_retention[0].mode == "GOVERNANCE" && aws_s3_bucket_object_lock_configuration.trust.rule[0].default_retention[0].days == 30
    error_message = "Governance retention must match the reviewed duration."
  }
}

run "private_database" {
  command = plan
  module { source = "./modules/database" }
  variables {
    name              = "fixture"
    db_class          = "db.t4g.micro"
    subnets           = ["subnet-00000000000000001", "subnet-00000000000000002"]
    security_group    = "sg-00000000000000001"
    storage_gib       = 20
    backups           = 7
    password_revision = 1
    final_snapshot    = "fixture-final"
    master_password   = "fixture-only-unused-credential"
  }
  assert {
    condition     = !aws_db_instance.ledger.publicly_accessible && aws_db_instance.ledger.storage_encrypted && aws_db_instance.ledger.deletion_protection && !aws_db_instance.ledger.skip_final_snapshot && aws_db_instance.ledger.backup_retention_period == 7
    error_message = "Database privacy, encryption and recovery controls are required."
  }
  assert {
    condition     = anytrue([for p in aws_db_parameter_group.tls.parameter : p.name == "rds.force_ssl" && p.value == "1"])
    error_message = "The database must require TLS."
  }
}

run "runtime_permissions" {
  command = plan
  module { source = "./modules/host" }
  variables {
    name           = "fixture"
    ami            = "ami-00000000000000000"
    instance_type  = "t3.medium"
    key_name       = "fixture"
    subnet         = "subnet-00000000000000001"
    security_group = "sg-00000000000000001"
    bucket_arn     = "arn:aws:s3:::ledgerlog-preflight-fixture"
  }
  assert {
    condition     = aws_instance.app.metadata_options[0].http_tokens == "required" && aws_instance.app.root_block_device[0].encrypted
    error_message = "The host requires IMDSv2 and encrypted storage."
  }
  assert {
    condition     = toset(flatten([for statement in jsondecode(aws_iam_role_policy.trust.policy).Statement : statement.Action])) == toset(["s3:ListBucket", "s3:ListBucketVersions", "s3:GetObject", "s3:GetObjectVersion", "s3:PutObject"])
    error_message = "The application role can only list, read and publish evidence."
  }
}
