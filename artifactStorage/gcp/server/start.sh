#!/usr/bin/env sh

EXTERNAL_URL_ARG=""
if [ -n "$EXTERNAL_URL" ]; then
  PUBLIC_HOST=$(echo "$EXTERNAL_URL" | sed 's|^http://||')
  EXTERNAL_URL_ARG="-external-url $EXTERNAL_URL -public-host $PUBLIC_HOST"
fi

/bin/fake-gcs-server -scheme http -port "$PORT" $EXTERNAL_URL_ARG &
SERVER_PID=$!

echo "Waiting for Google Cloud Storage to be ready on port $PORT..."
until wget -q --spider "http://localhost:$PORT/storage/v1/b?project=$PROJECT_ID" 2>/dev/null; do
  echo "Google Cloud Storage is not ready yet, retrying in 1s..."
  sleep 1
done

echo "Google Cloud Storage is ready, creating bucket..."
wget --post-data="{\"name\": \"$BUCKET_NAME\"}" \
  --header="Content-Type: application/json" \
  "http://localhost:$PORT/storage/v1/b?project=$PROJECT_ID" \
  -O /dev/stdout

echo "Bucket $BUCKET_NAME created successfully"
echo "Ready to serve!"
wait "$SERVER_PID"
