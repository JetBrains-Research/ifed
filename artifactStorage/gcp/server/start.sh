#!/usr/bin/env sh

/bin/fake-gcs-server -scheme http -port "$PORT" \
  -external-url "$IFED_EXTERNAL_URL" \
  -public-host "${IFED_PUBLIC_HOST:-$(echo "$IFED_EXTERNAL_URL" | sed 's|http://||')}" &
SERVER_PID=$!

echo "Waiting for Google Cloud Storage to be ready on port $PORT..."
until wget -q --spider "http://localhost:$PORT/storage/v1/b?project=$IFED_PROJECT_ID" 2>/dev/null; do
  echo "Google Cloud Storage is not ready yet, retrying in 1s..."
  sleep 1
done

echo "Google Cloud Storage is ready, creating bucket..."
wget --post-data="{\"name\": \"$IFED_BUCKET_NAME\"}" \
  --header="Content-Type: application/json" \
  "http://localhost:$PORT/storage/v1/b?project=$IFED_PROJECT_ID" \
  -O /dev/stdout

echo "Bucket $IFED_BUCKET_NAME created successfully"
echo "Ready to serve!"
wait "$SERVER_PID"
