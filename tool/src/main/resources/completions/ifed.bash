# ifed bash completion
# Commands: task data browse server agent upgrade

_ifed_words() {
  local word
  while IFS= read -r word; do
    COMPREPLY+=("$word ")
  done < <(compgen -W "$1" -- "$cur")
}

_ifed_dirs() {
  local dir
  while IFS= read -r dir; do
    COMPREPLY+=("${dir}/")
  done < <(compgen -d -- "$cur")
}

_ifed_files() {
  local f
  while IFS= read -r f; do
    if [ -d "$f" ]; then
      COMPREPLY+=("${f}/")
    else
      COMPREPLY+=("$f ")
    fi
  done < <(compgen -f -- "$cur")
}

_ifed_task_dir() {
  local dir
  while IFS= read -r dir; do
    if [ -f "$dir/type" ] && grep -qxE 'KOTLIN|PYTORCH' "$dir/type" 2>/dev/null; then
      COMPREPLY+=("$dir ")
    else
      COMPREPLY+=("${dir}/")
    fi
  done < <(compgen -d -- "$cur")
}

_ifed() {
  local cur="${COMP_WORDS[COMP_CWORD]}"
  local commands="task data browse server agent upgrade"
  local task_commands="kotlin pytorch run wait status play view logs"
  local data_commands="new store list info read"

  COMPREPLY=()

  case "${COMP_WORDS[1]}" in
    task)
      case "${COMP_WORDS[2]}" in
        kotlin|pytorch)
          case "$cur" in
            -*) _ifed_words "--help" ;;
            *)  _ifed_dirs ;;
          esac
          ;;
        run)
          case "$cur" in
            -*) _ifed_words "--server --wait --no-cleanup -i --input -o --output --help" ;;
            *)  _ifed_task_dir ;;
          esac
          ;;
        wait)
          case "$cur" in
            -*) _ifed_words "--server --output --help" ;;
            *)  _ifed_files ;;
          esac
          ;;
        status)
          case "$cur" in
            -*) _ifed_words "--server --help" ;;
          esac
          ;;
        play)
          case "$cur" in
            -*) _ifed_words "--help" ;;
            *)  _ifed_task_dir ;;
          esac
          ;;
        view)
          case "$cur" in
            -*) _ifed_words "--help" ;;
            *)  _ifed_files ;;
          esac
          ;;
        logs)
          case "$cur" in
            -*) _ifed_words "--project --follow -f --since --limit --help" ;;
          esac
          ;;
        *)
          _ifed_words "$task_commands"
          ;;
      esac
      ;;
    data)
      case "${COMP_WORDS[2]}" in
        new)
          case "$cur" in
            -*) _ifed_words "-n --name --help" ;;
            *)  _ifed_files ;;
          esac
          ;;
        store)
          case "$cur" in
            -*) _ifed_words "-s --store --force --help" ;;
            *)  _ifed_files ;;
          esac
          ;;
        list|info)
          case "$cur" in
            -*) _ifed_words "--help" ;;
            *)  _ifed_dirs ;;
          esac
          ;;
        read)
          case "$cur" in
            -*) _ifed_words "-n --limit --help" ;;
            *)  _ifed_dirs ;;
          esac
          ;;
        *)
          _ifed_words "$data_commands"
          ;;
      esac
      ;;
    browse)
      case "$cur" in
        -*) _ifed_words "--population --version --engine --gpu --os --arch --help" ;;
        *)  _ifed_words "stgn prod" ;;
      esac
      ;;
    server)
      case "$cur" in
        -*) _ifed_words "-p --port --work-dir --debug --help" ;;
        *)  _ifed_dirs ;;
      esac
      ;;
    agent)
      case "$cur" in
        -*) _ifed_words "--population --debug -v --version --share-log --share-log-key --share-log-level --help" ;;
        *)  _ifed_files ;;
      esac
      ;;
    upgrade)
      case "$cur" in
        -*) _ifed_words "-f --force -c --channel -V --version --help" ;;
      esac
      ;;
    completions)
      case "$cur" in
        -*) _ifed_words "--shell --print --help" ;;
      esac
      ;;
    *)
      case "$cur" in
        -*) _ifed_words "--info --help" ;;
        *)  _ifed_words "$commands" ;;
      esac
      ;;
  esac
}

complete -o nospace -F _ifed ifed
