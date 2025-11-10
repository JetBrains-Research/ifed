# warning: not for production
FROM temporalio/auto-setup:1.29.0
ENV FRONTEND_GRPC_PORT=8000
ENV FRONTEND_HTTP_PORT=8001
ENV BIND_ON_IP=0.0.0.0
EXPOSE 8000
EXPOSE 8001
COPY start.sh .
USER root
RUN apk add --no-cache tini
USER temporal
ENTRYPOINT ["/sbin/tini", "--"]
CMD ["/etc/temporal/start.sh"]