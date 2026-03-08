# ifed bash completion
# Commands: task data server agent upgrade completions

_ifed() {
  local cur prev words cword
  _init_completion || return

  local commands="task data server agent upgrade completions"
  local task_commands="new run wait status test view"
  local data_commands="spec set list info read"

  case "${words[1]}" in
    task)
      case "${words[2]}" in
        new)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "-t --type --help" -- "$cur")) ;;
            *)  _filedir -d ;;
          esac
          ;;
        run)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "--server --wait --no-cleanup -i --in -o --out --help" -- "$cur")) ;;
            *)  _filedir -d ;;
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
            *)  _filedir -d ;;
          esac
          ;;
        view)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "--help" -- "$cur")) ;;
            *)  _filedir ;;
          esac
          ;;
        *)
          COMPREPLY=($(compgen -W "$task_commands" -- "$cur"))
          ;;
      esac
      ;;
    data)
      case "${words[2]}" in
        spec)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "--help" -- "$cur")) ;;
          esac
          ;;
        set)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "--help" -- "$cur")) ;;
            *)  _filedir ;;
          esac
          ;;
        list|info|read)
          case "$cur" in
            -*) COMPREPLY=($(compgen -W "$( [ "${words[2]}" = "read" ] && echo "-n --limit" ) --help" -- "$cur")) ;;
            *)  _filedir -d ;;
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
