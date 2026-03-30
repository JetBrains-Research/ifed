FROM traefik:v3.6.12
RUN apk add --no-cache tini
RUN mkdir -p /var/log/traefik
RUN chown -R nobody:nogroup /usr/local/bin/traefik /entrypoint.sh /var/log/traefik
USER nobody
COPY api-gate/routing.yml /etc/traefik/dynamic.yml
