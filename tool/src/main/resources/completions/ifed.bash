# ifed bash completion
# Commands: task data server agent upgrade

_ifed() {
  local cur="${COMP_WORDS[COMP_CWORD]}"
  local commands="task data server agent upgrade"
  local task_commands="kotlin pytorch init run wait status test view logs"
  local data_commands="new store list info read"

  COMPREPLY=()

  case "${COMP_WORDS[1]}" in
    task)
      case "${COMP_WORDS[2]}" in
        kotlin|pytorch)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "--help" -- "$cur")) ;;
            *)  COMPREPLY=($(compgen -d -- "$cur")) ;;
          esac
          ;;
        init)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "--global --help" -- "$cur")) ;;
            *)  COMPREPLY=($(compgen -d -- "$cur")) ;;
          esac
          ;;
        run)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "--server --wait --no-cleanup -i --in -o --out --deps-dir --help" -- "$cur")) ;;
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
        logs)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "--project --follow -f --since --limit --help" -- "$cur")) ;;
          esac
          ;;
        *)
          COMPREPLY=($(compgen -W "$task_commands" -- "$cur"))
          ;;
      esac
      ;;
    data)
      case "${COMP_WORDS[2]}" in
        new)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "-n --name --help" -- "$cur")) ;;
          esac
          ;;
        store)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "-s --store --force --help" -- "$cur")) ;;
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
        -*) COMPREPLY=($(compgen -W "-p --port --work-dir --debug --deps-dir --help" -- "$cur")) ;;
      esac
      ;;
    agent)
      case "$cur" in
        -*) COMPREPLY=($(compgen -W "--population --debug -v --version --share-log --share-log-key --share-log-level --help" -- "$cur")) ;;
      esac
      ;;
    upgrade)
      case "$cur" in
        -*) COMPREPLY=($(compgen -W "-f --force -c --channel -V --version --help" -- "$cur")) ;;
      esac
      ;;
    completions)
      case "$cur" in
        -*) COMPREPLY=($(compgen -W "--shell --print --help" -- "$cur")) ;;
      esac
      ;;
    *)
      case "$cur" in
        -*) COMPREPLY=($(compgen -W "--info --help" -- "$cur")) ;;
        *)  COMPREPLY=($(compgen -W "$commands" -- "$cur")) ;;
      esac
      ;;
  esac
}

complete -F _ifed ifed
