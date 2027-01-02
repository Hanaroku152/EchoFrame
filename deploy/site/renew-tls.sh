#!/bin/sh
set -eu
config=${1:-/opt/tianmu-site/config}
cert_name=${2:-${SITE_TLS_CERT_NAME:-}}
container=${SITE_FRONTEND_CONTAINER:-tianmu-site-frontend-1}
case "$config" in
  /*) ;;
  *) echo 'Config path must be absolute' >&2; exit 1 ;;
esac
case "$config" in
  *:*) echo 'Config path must not contain colons' >&2; exit 1 ;;
esac
case "$cert_name" in
  ''|.*|*/*|*:*|*[!A-Za-z0-9._-]*) echo 'Provide a valid certificate name (domain or IP) as argument 2 or SITE_TLS_CERT_NAME' >&2; exit 1 ;;
esac
case "$container" in
  ''|*[!A-Za-z0-9._-]*) echo 'Invalid frontend container name' >&2; exit 1 ;;
esac
docker run --rm \
  -v "$config/letsencrypt:/etc/letsencrypt" \
  -v "$config/acme-webroot:/var/www/acme" \
  certbot/certbot:v5.4.0 renew --non-interactive --quiet
certificate="$config/letsencrypt/live/$cert_name"
openssl x509 -in "$certificate/fullchain.pem" -noout -checkend 86400 >/dev/null
cert_pub=$(openssl x509 -in "$certificate/fullchain.pem" -pubkey -noout | openssl sha256)
key_pub=$(openssl pkey -in "$certificate/privkey.pem" -pubout | openssl sha256)
if [ "$cert_pub" != "$key_pub" ]; then
  echo 'Certificate and private key do not match' >&2
  exit 1
fi
has_prev_cert=0
has_prev_key=0
if [ -f "$config/tls/cert.pem" ]; then
  cp -p "$config/tls/cert.pem" "$config/tls/cert.pem.prev"
  has_prev_cert=1
fi
if [ -f "$config/tls/key.pem" ]; then
  cp -p "$config/tls/key.pem" "$config/tls/key.pem.prev"
  has_prev_key=1
fi
swapped=0
rollback() {
  if [ "$swapped" -eq 1 ]; then
    swapped=0
    if [ "$has_prev_cert" -eq 1 ] && [ -f "$config/tls/cert.pem.prev" ]; then mv "$config/tls/cert.pem.prev" "$config/tls/cert.pem"; elif [ "$has_prev_cert" -eq 0 ]; then rm -f "$config/tls/cert.pem"; fi
    if [ "$has_prev_key" -eq 1 ] && [ -f "$config/tls/key.pem.prev" ]; then mv "$config/tls/key.pem.prev" "$config/tls/key.pem"; elif [ "$has_prev_key" -eq 0 ]; then rm -f "$config/tls/key.pem"; fi
  fi
  rm -f "$config/tls/cert.pem.new" "$config/tls/key.pem.new"
}
trap 'rc=$?; if [ "$rc" -ne 0 ]; then rollback; fi' EXIT
trap 'rollback; exit 130' INT TERM HUP
install -m 0644 "$certificate/fullchain.pem" "$config/tls/cert.pem.new"
install -m 0600 "$certificate/privkey.pem" "$config/tls/key.pem.new"
swapped=1
mv "$config/tls/cert.pem.new" "$config/tls/cert.pem"
mv "$config/tls/key.pem.new" "$config/tls/key.pem"
if ! docker exec "$container" nginx -t; then
  rollback
  echo 'Nginx config test failed; restored previous TLS files' >&2
  exit 1
fi
if ! docker exec "$container" nginx -s reload; then
  rollback
  echo 'Nginx reload failed; restored previous TLS files' >&2
  exit 1
fi
swapped=0
trap - EXIT INT TERM HUP
rm -f "$config/tls/cert.pem.prev" "$config/tls/key.pem.prev"
