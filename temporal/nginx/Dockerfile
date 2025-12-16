FROM nginx:1.25-alpine

# Copy nginx configuration
COPY nginx.conf /etc/nginx/nginx.conf

# Expose ports
EXPOSE 8000 8001 8080

CMD ["nginx", "-g", "daemon off;"]
