FROM fsouza/fake-gcs-server:1.52.3
COPY start.sh .
ENV PORT=8000
EXPOSE 8000
RUN apk add --no-cache tini
ENTRYPOINT ["/sbin/tini", "--"]
CMD ["./start.sh"]
