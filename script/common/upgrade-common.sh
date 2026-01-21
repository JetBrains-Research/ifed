: "${NAMESPACE:=default}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[1]}")" && pwd)"

show_debug_info() {
  echo ""
  echo "=== Deployment failed. Showing debug information ==="
  echo ""
  echo "Pod status:"
  kubectl get pods -n "$NAMESPACE" -l "$POD_SELECTOR"
  echo ""
  echo "Recent events:"
  kubectl get events -n "$NAMESPACE" --sort-by='.lastTimestamp' | tail -20
  echo ""
  local log_selector="${LOG_SELECTOR:-$POD_SELECTOR}"
  echo "Logs (selector: $log_selector):"
  kubectl logs -n "$NAMESPACE" -l "$log_selector" --tail=50 2>/dev/null || echo "No logs available"
  echo ""
  echo "Pod descriptions:"
  kubectl describe pods -n "$NAMESPACE" -l "$POD_SELECTOR" | head -100
}
