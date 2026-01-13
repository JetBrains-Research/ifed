# warning: not for production
FROM temporalio/auto-setup:1.29.0
EXPOSE 8000
EXPOSE 8001
COPY start.sh /etc/temporal/start.sh
USER root
RUN apk add --no-cache tini
USER temporal
ENTRYPOINT ["/sbin/tini", "--"]
CMD ["/etc/temporal/start.sh"]
