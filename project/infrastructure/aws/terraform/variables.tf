variable "account_id" {
  type = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.account_id))
    error_message = "Supply the reviewed AWS account ID."
  }
}
variable "region" { type = string }
variable "name" {
  type    = string
  default = "ledgerlog"
  validation {
    condition     = can(regex("^[a-z][a-z0-9]{1,25}$", var.name))
    error_message = "Use a short lowercase deployment identifier."
  }
}
variable "zones" {
  type = list(string)
  validation {
    condition     = length(var.zones) == 2 && length(distinct(var.zones)) == 2 && alltrue([for z in var.zones : startswith(z, var.region)])
    error_message = "Choose two distinct availability zones in the deployment region."
  }
}
variable "access_cidr" {
  type = string
  validation {
    condition     = can(cidrnetmask(var.access_cidr)) && try(tonumber(split("/", var.access_cidr)[1]) > 0, false)
    error_message = "Choose the trusted IPv4 client and management range."
  }
}
variable "bucket" { type = string }
variable "ami" { type = string }
variable "key_name" { type = string }
variable "instance_type" {
  type    = string
  default = "t3.medium"
}
variable "db_class" {
  type    = string
  default = "db.t4g.micro"
}
variable "storage_gib" {
  type    = number
  default = 20
}
variable "backup_days" {
  type    = number
  default = 7
  validation {
    condition     = var.backup_days >= 1 && var.backup_days <= 35 && floor(var.backup_days) == var.backup_days
    error_message = "Choose 1 to 35 backup days."
  }
}
variable "retention_days" {
  type = number
  validation {
    condition     = var.retention_days >= 1 && floor(var.retention_days) == var.retention_days
    error_message = "Choose a positive whole number of governance retention days."
  }
}
variable "master_password" {
  type      = string
  sensitive = true
  ephemeral = true
}
variable "password_revision" {
  type    = number
  default = 1
}
variable "final_snapshot" { type = string }
