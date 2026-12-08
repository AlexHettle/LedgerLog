variable "name" { type = string }
variable "ami" { type = string }
variable "instance_type" { type = string }
variable "key_name" { type = string }
variable "subnet" { type = string }
variable "security_group" { type = string }
variable "bucket_arn" { type = string }

resource "aws_iam_role" "runtime" {
  name_prefix = "${var.name}-"
  assume_role_policy = jsonencode({
    Version   = "2012-10-17"
    Statement = [{ Effect = "Allow", Principal = { Service = "ec2.amazonaws.com" }, Action = "sts:AssumeRole" }]
  })
}
resource "aws_iam_role_policy" "trust" {
  role = aws_iam_role.runtime.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      { Effect = "Allow", Action = ["s3:ListBucket", "s3:ListBucketVersions"], Resource = var.bucket_arn },
      { Effect = "Allow", Action = ["s3:GetObject", "s3:GetObjectVersion", "s3:PutObject"],
      Resource = ["${var.bucket_arn}/registry/*", "${var.bucket_arn}/checkpoints/*"] }
    ]
  })
}
resource "aws_iam_instance_profile" "runtime" {
  name_prefix = "${var.name}-"
  role        = aws_iam_role.runtime.name
}
resource "aws_instance" "app" {
  ami                         = var.ami
  instance_type               = var.instance_type
  key_name                    = var.key_name
  subnet_id                   = var.subnet
  vpc_security_group_ids      = [var.security_group]
  associate_public_ip_address = true
  iam_instance_profile        = aws_iam_instance_profile.runtime.name
  metadata_options {
    http_endpoint               = "enabled"
    http_tokens                 = "required"
    http_put_response_hop_limit = 2
  }
  root_block_device {
    encrypted   = true
    volume_type = "gp3"
    volume_size = 30
  }
  tags = { Name = var.name }
}
output "address" { value = aws_instance.app.public_ip }
