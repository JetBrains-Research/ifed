FROM gcr.io/google.com/cloudsdktool/google-cloud-cli:emulators
EXPOSE 8000
ENV PORT=8000
RUN apt-get update && apt-get install -y --no-install-recommends tini && rm -rf /var/lib/apt/lists/*
RUN mkdir -p /opt/data
COPY entrypoint.sh .
ENTRYPOINT [ "/usr/bin/tini", "--" ]
CMD ["./entrypoint.sh"]
