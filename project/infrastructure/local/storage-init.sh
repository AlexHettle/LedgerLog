#!/bin/sh
set -eu
mc alias set owner http://minio:9000 ledgerlog-owner "$(cat /run/owner/password)" >/dev/null
mc mb --ignore-existing "owner/$S3_BUCKET"
mc version enable "owner/$S3_BUCKET"
cat > /tmp/reader-policy.json <<EOF
{"Version":"2012-10-17","Statement":[
  {"Effect":"Allow","Action":["s3:ListBucket","s3:ListBucketVersions","s3:GetBucketLocation"],"Resource":"arn:aws:s3:::$S3_BUCKET"},
  {"Effect":"Allow","Action":["s3:GetObject","s3:GetObjectVersion"],"Resource":["arn:aws:s3:::$S3_BUCKET/registry/*","arn:aws:s3:::$S3_BUCKET/checkpoints/*"]}
]}
EOF
mc admin policy create owner ledgerlog-reader /tmp/reader-policy.json
if ! mc admin user info owner ledgerlog-runtime >/dev/null 2>&1; then
    mc admin user add owner ledgerlog-runtime "$(cat /run/storage/storage.secret-key)" >/dev/null
fi
mc alias set --api S3v4 runtime http://minio:9000 ledgerlog-runtime "$(cat /run/storage/storage.secret-key)" >/dev/null
reader_policies=$(mc admin user info owner ledgerlog-runtime | sed -n 's/^PolicyName: *//p' | tr ',' '\n')
if ! printf '%s\n' "$reader_policies" | grep -Fxq ledgerlog-reader; then
    mc admin policy attach owner ledgerlog-reader --user ledgerlog-runtime
fi
if printf '%s\n' "$reader_policies" | grep -Fxq readonly; then
    mc admin policy detach owner readonly --user ledgerlog-runtime
fi
mc ls --versions "runtime/$S3_BUCKET/" >/dev/null

# A separate API identity can create registry objects. Only the owner can remove versions.
cat > /tmp/registration-policy.json <<EOF
{"Version":"2012-10-17","Statement":[
  {"Effect":"Allow","Action":["s3:ListBucket","s3:ListBucketVersions","s3:GetBucketLocation"],"Resource":"arn:aws:s3:::$S3_BUCKET"},
  {"Effect":"Allow","Action":["s3:GetObject","s3:GetObjectVersion","s3:PutObject"],"Resource":["arn:aws:s3:::$S3_BUCKET/registry/*","arn:aws:s3:::$S3_BUCKET/archives/*"]},
  {"Effect":"Allow","Action":["s3:GetObjectVersion"],"Resource":"arn:aws:s3:::$S3_BUCKET/checkpoints/*"}
]}
EOF
mc admin policy create owner ledgerlog-registration /tmp/registration-policy.json
if ! mc admin user info owner ledgerlog-registration >/dev/null 2>&1; then
    mc admin user add owner ledgerlog-registration "$(cat /run/registration/storage.secret-key)" >/dev/null
fi
mc alias set --api S3v4 writer http://minio:9000 ledgerlog-registration "$(cat /run/registration/storage.secret-key)" >/dev/null
if ! mc ls --versions "writer/$S3_BUCKET" >/dev/null 2>&1; then
    mc admin policy attach owner ledgerlog-registration --user ledgerlog-registration
fi
mc ls --versions "writer/$S3_BUCKET" >/dev/null

cat > /tmp/worker-policy.json <<EOF
{"Version":"2012-10-17","Statement":[
  {"Effect":"Allow","Action":["s3:ListBucket","s3:ListBucketVersions","s3:GetBucketLocation"],"Resource":"arn:aws:s3:::$S3_BUCKET"},
  {"Effect":"Allow","Action":["s3:GetObject","s3:GetObjectVersion"],"Resource":["arn:aws:s3:::$S3_BUCKET/registry/*","arn:aws:s3:::$S3_BUCKET/checkpoints/*"]},
  {"Effect":"Allow","Action":["s3:PutObject"],"Resource":"arn:aws:s3:::$S3_BUCKET/checkpoints/*"}
]}
EOF
mc admin policy create owner ledgerlog-verification /tmp/worker-policy.json
if ! mc admin user info owner ledgerlog-worker >/dev/null 2>&1; then
    mc admin user add owner ledgerlog-worker "$(cat /run/worker-storage/storage.secret-key)" >/dev/null
fi
mc alias set --api S3v4 worker http://minio:9000 ledgerlog-worker "$(cat /run/worker-storage/storage.secret-key)" >/dev/null
if ! mc ls --versions "worker/$S3_BUCKET" >/dev/null 2>&1; then
    mc admin policy attach owner ledgerlog-verification --user ledgerlog-worker
fi
mc ls --versions "worker/$S3_BUCKET" >/dev/null
