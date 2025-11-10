FROM fsouza/fake-gcs-server:1.52.3
COPY entrypoint.sh .
ENV PORT=8000
EXPOSE 8000
RUN apk add --no-cache tini
ENTRYPOINT ["/sbin/tini", "--"]
CMD ["./entrypoint.sh"]