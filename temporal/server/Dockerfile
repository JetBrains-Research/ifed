# warning: not for production
FROM temporalio/auto-setup:1.29.0
ENV FRONTEND_GRPC_PORT=8000
ENV FRONTEND_HTTP_PORT=8001
ENV BIND_ON_IP=0.0.0.0
EXPOSE 8000
EXPOSE 8001
COPY start.sh /etc/temporal/start.sh
USER root
RUN apk add --no-cache tini
COPY docker_tls.yaml /etc/temporal/config/docker.yaml
RUN chown -R temporal:temporal /etc/temporal/config
USER temporal
ENTRYPOINT ["/sbin/tini", "--"]
CMD ["/etc/temporal/start.sh"]
