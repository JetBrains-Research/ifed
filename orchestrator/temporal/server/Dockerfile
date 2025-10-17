# warning: not for production
FROM temporalio/auto-setup:1.29.0
ENV FRONTEND_GRPC_PORT=8000
EXPOSE 8000
COPY cmd.sh .
USER root
RUN apk add --no-cache tini
USER temporal
ENTRYPOINT ["/sbin/tini", "--"]
CMD ["/etc/temporal/cmd.sh"]