# ifed bash completion
# Commands: task data server agent upgrade completions

_ifed() {
  local cur="${COMP_WORDS[COMP_CWORD]}"
  local commands="task data server agent upgrade completions"
  local task_commands="new run wait status test view"
  local data_commands="spec set list info read"

  case "${COMP_WORDS[1]}" in
    task)
      case "${COMP_WORDS[2]}" in
        new)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "-t --type --help" -- "$cur")) ;;
            *)  COMPREPLY=($(compgen -d -- "$cur")) ;;
          esac
          ;;
        run)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "--server --wait --no-cleanup -i --in -o --out --help" -- "$cur")) ;;
            *)  COMPREPLY=($(compgen -d -- "$cur")) ;;
          esac
          ;;
        wait)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "--server --out --help" -- "$cur")) ;;
          esac
          ;;
        status)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "--server --help" -- "$cur")) ;;
          esac
          ;;
        test)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "--help" -- "$cur")) ;;
            *)  COMPREPLY=($(compgen -d -- "$cur")) ;;
          esac
          ;;
        view)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "--help" -- "$cur")) ;;
            *)  COMPREPLY=($(compgen -f -- "$cur")) ;;
          esac
          ;;
        *)
          COMPREPLY=($(compgen -W "$task_commands" -- "$cur"))
          ;;
      esac
      ;;
    data)
      case "${COMP_WORDS[2]}" in
        spec)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "--help" -- "$cur")) ;;
          esac
          ;;
        set)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "--help" -- "$cur")) ;;
            *)  COMPREPLY=($(compgen -f -- "$cur")) ;;
          esac
          ;;
        list|info)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "--help" -- "$cur")) ;;
            *)  COMPREPLY=($(compgen -d -- "$cur")) ;;
          esac
          ;;
        read)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "-n --limit --help" -- "$cur")) ;;
            *)  COMPREPLY=($(compgen -d -- "$cur")) ;;
          esac
          ;;
        *)
          COMPREPLY=($(compgen -W "$data_commands" -- "$cur"))
          ;;
      esac
      ;;
    server)
      case "$cur" in
        -*) COMPREPLY=($(compgen -W "-p --port --work-dir --debug --help" -- "$cur")) ;;
      esac
      ;;
    agent)
      case "$cur" in
        -*) COMPREPLY=($(compgen -W "--population --debug --version --help" -- "$cur")) ;;
      esac
      ;;
    upgrade)
      case "$cur" in
        -*) COMPREPLY=($(compgen -W "-f --force --help" -- "$cur")) ;;
      esac
      ;;
    completions)
      case "$cur" in
        -*) COMPREPLY=($(compgen -W "--shell --print --help" -- "$cur")) ;;
      esac
      ;;
    *)
      case "$cur" in
        -*) COMPREPLY=($(compgen -W "-v --version --help" -- "$cur")) ;;
        *)  COMPREPLY=($(compgen -W "$commands" -- "$cur")) ;;
      esac
      ;;
  esac
}

complete -F _ifed ifed
