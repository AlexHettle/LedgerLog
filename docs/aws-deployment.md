# AWS deployment guide

Use Terraform to provision the host, database and evidence bucket. The production Compose stack runs on the host. [Terraform modules](../project/infrastructure/aws/terraform) · [Standalone Compose stack](../project/infrastructure/aws/compose.yaml)

## Architecture and decisions to review

One Linux x86-64 EC2 host runs Nginx, the API and the worker. A one-shot migration container runs first. The host accepts HTTPS and SSH from the configured client/management CIDR. RDS PostgreSQL 17 uses encrypted gp3 storage, private subnets in two zones, and a security group permitting port 5432 only from the host security group. The sample RDS deployment is single-AZ. Losing the host interrupts service.

S3 uses bucket-owner enforcement, blocked public access, SSE-S3, versioning and a default governance retention on new object versions. The bucket policy requires secure transport. The API and worker share the EC2 instance role and its access to the two evidence prefixes. The role can read versions and publish objects. Administrative actions, deletion and governance bypass require a separate identity. The SDK gets temporary credentials through IMDSv2 and selects the regional S3 endpoint. Local Compose continues to use MinIO. [AWS Object Lock](https://docs.aws.amazon.com/AmazonS3/latest/userguide/object-lock.html) · [EC2 metadata settings](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/configuring-instance-metadata-options.html)

Before approving an account-backed plan, select the account, region, two available zones, an official Ubuntu Server 24.04 amd64 AMI, existing SSH public key, client CIDR, unique bucket and final snapshot names. Select an existing hostname and a certificate trusted by browsers and the producer JVM. Record who will renew it. The example uses a 30-day governance window, seven days of RDS backups, a t3.medium host with 30 GiB encrypted EBS, and a db.t4g.micro instance with 20 GiB. Review workload, region availability, backup and retention obligations before adopting these values. [Example inputs](../project/infrastructure/aws/terraform/terraform.tfvars.example)

Estimate EC2 hours, burst credits if applicable, public IPv4 hours, EBS and snapshots, RDS hours/storage/backups, S3 version growth/requests and data transfer in the selected region. Include final snapshots and retained objects beyond the pilot end date. Record the monthly estimate, budget and planned cleanup date with the reviewed plan. [AWS Pricing Calculator](https://calculator.aws/)

For a continuous pilot, enter 730 EC2 hours, 730 RDS hours, 730 public IPv4 hours, 30 GiB-month of gp3 EBS and 20 GiB-month of gp3 RDS storage in the estimate. Add incremental RDS backup storage, EBS snapshots and retained S3 versions. For S3, estimate registry revisions and published checkpoints per day multiplied by their measured size and the time until actual disposal. Storage charges continue after the governance window expires. Ordinary events are stored in PostgreSQL. Region, run duration, object counts and transfer volume determine the dollar estimate.

## Repeat account-free checks

From `project/infrastructure/aws/terraform/`, use Terraform 1.11 or later in the 1.x series. The lock file covers Windows and Linux amd64. Initialization downloads the pinned provider. The test uses a mock provider and plan-only runs.

```sh
terraform fmt -check -recursive
terraform init -backend=false
terraform validate
terraform test
```

From the `project/` folder, build both images for the deployment architecture. Choose a new output directory for each bundle. The same backend image runs migrations, the API and the worker. The local fixture exercises PostgreSQL hostname verification and the production HTTPS configuration.

```powershell
./infrastructure/aws/build-images.ps1 -Tag 0.1.0-deploy.1 -OutputDirectory ../test-results/aws-transfer
./infrastructure/aws/checks/local.ps1 -Tag 0.1.0-deploy.1
docker compose -p ledgerlog-test -f compose.test.yaml run --build --rm test-suite
```

## Plan and provision

1. Copy the Terraform directory to an encrypted, access-restricted directory outside sync and source control. The solo setup uses the local backend with state locking. Restrict access to its state, backups and saved plan. Keep an encrypted recoverable copy after changes. Use short-lived AWS credentials for the deployment identity.
2. Copy `terraform.tfvars.example` to `terraform.tfvars` and replace the sample values. Check the target identity with `aws sts get-caller-identity`. Record a strong RDS master password in the operator's password store. Terraform receives it as an ephemeral, write-only input. Supply the same value again when applying a saved plan. Increment `password_revision` on an intentional rotation. [Provider password handling](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/db_instance)
3. From that private directory, use Bash to read the password privately and review the plan.

```bash
umask 077
read -rsp "RDS master password: " TF_VAR_master_password && echo
export TF_VAR_master_password
terraform init
terraform plan -out=deployment.tfplan
terraform show deployment.tfplan
```

4. After infrastructure, cost and deployment approval, run `terraform apply deployment.tfplan`, then `unset TF_VAR_master_password`. Capture the four Terraform outputs. Check RDS is available, its parameter group is in sync and its endpoint matches `db_host`. Check S3 default retention and versioning before accepting any writes. Allow S3 versioning to propagate on first enablement. [AWS versioning propagation guidance](https://docs.aws.amazon.com/AmazonS3/latest/userguide/manage-versioning-examples.html)
5. Point the chosen hostname at the host address and verify the SSH host key through a trusted channel. The assigned public address may change after a stop/start. Use the agreed certificate issuance method, such as DNS validation, and keep its renewal instructions with the host backup.

## Prepare the host and start the stack

Transfer the image archive, its two manifests and the files from `project/infrastructure/aws/` over verified SSH/SCP. Compare the archive SHA-256 to the value recorded on the build machine. On the approved Ubuntu host install Docker, Compose v2, PostgreSQL client and OpenSSL. For the Ubuntu-packaged engine use `sudo apt-get update && sudo apt-get install docker.io docker-compose-v2 postgresql-client openssl ca-certificates curl`, then `sudo systemctl enable --now docker`. Run `docker compose version` with the same privileges used for deployment.

From the transferred image directory:

```sh
sha256sum -c SHA256SUMS
sudo docker load -i images.tar
while read -r name digest; do
  test "$(sudo docker image inspect --format '{{.Id}}' "$name")" = "$digest" || exit 1
done < image-ids.txt
```

In a private root shell on EC2, set `DB_HOST` to the exact RDS endpoint. Download the current CA bundle for the selected AWS partition. The example below uses commercial regions. Install your certificate chain and private key as `/etc/ledgerlog/tls/fullchain.pem` and `privkey.pem`. The Nginx process (UID 101) needs read access to the key and directory. Use a root-owned TLS directory with group 101 and mode 0750, and a root-owned key with group 101 and mode 0640. Reload Nginx after renewal. [RDS PostgreSQL certificate verification](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/PostgreSQL.Concepts.General.SSL.html)

```bash
umask 077
install -d -m 0700 /etc/ledgerlog/owner
install -d -m 0755 /etc/ledgerlog/ca
curl -fsS https://truststore.pki.rds.amazonaws.com/global/global-bundle.pem -o /etc/ledgerlog/ca/rds.pem
chmod 0444 /etc/ledgerlog/ca/rds.pem
read -rsp "RDS master password: " owner_password && echo
printf '%s' "$owner_password" > /etc/ledgerlog/owner/spring.datasource.password
unset owner_password
DB_HOST="$DB_HOST" sh ./prepare-host.sh
```

The host script generates the application and bootstrap passwords once, prepares the signing and witness directories, creates the runtime SQL role and verifies its TLS login. On host replacement, restore the existing secret, identity and witness directories **before** running it.

Create a mode-0600 `.env` alongside the transferred `compose.yaml` using the actual `DB_HOST`, `AWS_REGION`, `TRUST_BUCKET` and `DEPLOY_TAG` values. Run the following from that directory:

```sh
sudo docker compose config --quiet
sudo docker compose up -d --wait
sudo docker compose ps -a
```

Confirm migration exited zero and the other three services are healthy. Check `https://<chosen-hostname>/api/v1/health` with a client that trusts the certificate. Sign in to the console with the generated bootstrap password. Preserve the protected host directories and independently store the public pins and the latest trusted checkpoint references.

## Verify the deployment

From `project/` on the approved client network, run the smoke check using PowerShell 7, Docker and AWS CLI v2. Supply an audit identity with version read and retention-read access on the configured bucket. The script registers its own synthetic producer, signs and ingests one payment, finds it via the search API, queues a full historical scan, fetches the exact S3 version independently, compares its SHA-256 and checks effective governance retention. It revokes its issued producer credential and removes its local key volume. The signed test record and protected checkpoint remain available for audit. [Cloud smoke script](../project/infrastructure/aws/check-cloud.ps1)

```powershell
docker build --platform linux/amd64 -f demo/Dockerfile -t ledgerlog-cloud-smoke:local .
./infrastructure/aws/check-cloud.ps1 -Console $ConsoleOrigin -Bucket $Bucket -Region $Region -DemoImage ledgerlog-cloud-smoke:local -Admin (Get-Credential)
```

Save the smoke output and independently query RDS from EC2 over a verified TLS connection. Compare the returned record UUID and checkpoint digest with these read-only SQL checks in psql. Paste the smoke result values at the prompts.

```sql
\prompt 'Record UUID: ' record
\prompt 'Checkpoint digest: ' digest
SELECT id, sequence_no, event, payload->>'amount' AS amount
  FROM log_records WHERE id = :'record'::uuid;
SELECT sequence_no, digest, object_version FROM integrity_checkpoints WHERE digest = :'digest';
SELECT ssl, version, cipher FROM pg_stat_ssl WHERE pid = pg_backend_pid();
```

Expected evidence is sequence 1, amount 50000, the same S3 version as the worker, and an encrypted database session. Confirm AWS reports encrypted private RDS with automated backups, an encrypted EC2 root disk, enforced bucket public-access blocks and bucket versioning. Record the actual hostname, date, image IDs and operator results at that time.

## Backup, rollback and cleanup

- Keep RDS automated backups and take a manual snapshot before schema changes. Preserve S3 object versions. Coordinate encrypted snapshots or protected copies of `/etc/ledgerlog` and `/var/lib/ledgerlog` with the database boundary. Preserve producer queues and keys at each producer. Store expected root pins and checkpoint versions independently of the host. [Recovery sequence](operations.md)
- For an upgrade, retain the current image archive and IDs. Quiesce producers, complete scans and take a compatible backup. After importing the next images, stop the API and worker, run the migration for the new tag, start the stack and perform the smoke check. Roll back only to images compatible with the active schema. If restoring a database snapshot, restore into a separate instance, update the endpoint, reconcile the witness and protected versions, and verify streams before reopening writes.
- For an approved teardown, stop ingestion, retain the required evidence, take the final snapshots and inventory every S3 version. A separate approved administrative change must disable RDS deletion protection before destruction. Review the destroy plan and unique final snapshot identifier. Empty the bucket only after approved retention expiry and disposition. A privileged governance exception belongs to an independently authorized administrator. Keep bypass and delete permissions away from the runtime role. Retained snapshots, image backups and object versions can continue to incur charges after compute shutdown.
