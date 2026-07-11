# warning: not for production
FROM temporalio/auto-setup:1.29.0
EXPOSE 8000
EXPOSE 8001
EXPOSE 9090
COPY start.sh /etc/temporal/start.sh
COPY config_template.yaml /etc/temporal/config/config_template.yaml
USER root
RUN apk add --no-cache tini
USER temporal
ENTRYPOINT ["/sbin/tini", "--"]
CMD ["/etc/temporal/start.sh"]
