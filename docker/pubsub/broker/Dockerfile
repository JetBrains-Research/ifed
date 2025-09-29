FROM gcr.io/google.com/cloudsdktool/google-cloud-cli:emulators

RUN mkdir -p /opt/data
COPY entrypoint.sh .
ENTRYPOINT ["./entrypoint.sh"]
