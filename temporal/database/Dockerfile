FROM postgres:17.6
ENV POSTGRES_USER=temporal
ENV POSTGRES_PASSWORD=temporal
ENV PGPORT=8000
EXPOSE 8000
CMD [ "postgres", "-c", "log_min_messages=ERROR", "-c", "log_min_error_statement=ERROR", "-c", "log_connections=off" ]
