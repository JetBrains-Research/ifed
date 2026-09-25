# ifed fish completion
# Commands: task data browse server agent upgrade login

function __ifed_task_dirs
  set -l token (commandline -ct)
  for dir in $token*/
    set -l d (string trim -r -c '/' -- $dir)
    if test -f "$d/type"
      set -l content (string trim -- (cat "$d/type" 2>/dev/null))
      if test "$content" = KOTLIN -o "$content" = PYTORCH
        echo $d
        continue
      end
    end
    echo $dir
  end
end

set -l commands task data browse server agent upgrade login
set -l task_commands kotlin pytorch run wait status play view logs
set -l data_commands new store list info read

# Disable file completions by default
complete -c ifed -f

# Top-level commands
complete -c ifed -n "not __fish_seen_subcommand_from $commands" -a task -d "Federated task commands"
complete -c ifed -n "not __fish_seen_subcommand_from $commands" -a data -d "Dataset management commands"
complete -c ifed -n "not __fish_seen_subcommand_from $commands" -a login -d "Sign in with Google"
complete -c ifed -n "not __fish_seen_subcommand_from $commands" -a browse -d "Browse available agents by criteria"
complete -c ifed -n "not __fish_seen_subcommand_from $commands" -a server -d "Start IFED server"
complete -c ifed -n "not __fish_seen_subcommand_from $commands" -a agent -d "Start IFED agent"
complete -c ifed -n "not __fish_seen_subcommand_from $commands" -a upgrade -d "Upgrade ifed to latest version"
complete -c ifed -n "not __fish_seen_subcommand_from $commands" -l info -d "Show tool information"

# task subcommands
complete -c ifed -n "__fish_seen_subcommand_from task; and not __fish_seen_subcommand_from $task_commands" -a kotlin -d "Create new Kotlin task"
complete -c ifed -n "__fish_seen_subcommand_from task; and not __fish_seen_subcommand_from $task_commands" -a pytorch -d "Create new PyTorch task"
complete -c ifed -n "__fish_seen_subcommand_from task; and not __fish_seen_subcommand_from $task_commands" -a run -d "Run federated compute task"
complete -c ifed -n "__fish_seen_subcommand_from task; and not __fish_seen_subcommand_from $task_commands" -a wait -d "Wait for task result"
complete -c ifed -n "__fish_seen_subcommand_from task; and not __fish_seen_subcommand_from $task_commands" -a status -d "Get task status"
complete -c ifed -n "__fish_seen_subcommand_from task; and not __fish_seen_subcommand_from $task_commands" -a play -d "Run test() from plan"
complete -c ifed -n "__fish_seen_subcommand_from task; and not __fish_seen_subcommand_from $task_commands" -a view -d "View deserialized state"
complete -c ifed -n "__fish_seen_subcommand_from task; and not __fish_seen_subcommand_from $task_commands" -a logs -d "View agent logs for a task"

# task kotlin/pytorch
complete -c ifed -n "__fish_seen_subcommand_from kotlin pytorch" -F

# task run
complete -c ifed -n "__fish_seen_subcommand_from run" -s s -l server -d "IFED server" -xa "simulation stgn prod"
complete -c ifed -n "__fish_seen_subcommand_from run" -l wait -d "Wait for completion"
complete -c ifed -n "__fish_seen_subcommand_from run" -l no-cleanup -d "Keep temporary files"
complete -c ifed -n "__fish_seen_subcommand_from run" -s i -l in -d "Init state file" -F
complete -c ifed -n "__fish_seen_subcommand_from run" -s o -l out -d "Result state file" -F
complete -c ifed -n "__fish_seen_subcommand_from run" -f -a '(__ifed_task_dirs)'

# task wait
complete -c ifed -n "__fish_seen_subcommand_from wait" -l server -d "IFED server endpoint"
complete -c ifed -n "__fish_seen_subcommand_from wait" -l out -d "Result file path" -F

# task status
complete -c ifed -n "__fish_seen_subcommand_from status" -s s -l server -d "IFED server" -xa "stgn prod"

# task play
complete -c ifed -n "__fish_seen_subcommand_from play" -f -a '(__ifed_task_dirs)'

# task view
complete -c ifed -n "__fish_seen_subcommand_from view" -F

# task logs
complete -c ifed -n "__fish_seen_subcommand_from logs" -l project -d "GCP project ID"
complete -c ifed -n "__fish_seen_subcommand_from logs" -s f -l follow -d "Follow logs (poll every 5s)"
complete -c ifed -n "__fish_seen_subcommand_from logs" -l since -d "How far back (e.g. 1h, 30m)"
complete -c ifed -n "__fish_seen_subcommand_from logs" -l limit -d "Max entries to show"

# data subcommands
complete -c ifed -n "__fish_seen_subcommand_from data; and not __fish_seen_subcommand_from $data_commands" -a new -d "Generate dataset YAML template"
complete -c ifed -n "__fish_seen_subcommand_from data; and not __fish_seen_subcommand_from $data_commands" -a store -d "Create datastore from YAML"
complete -c ifed -n "__fish_seen_subcommand_from data; and not __fish_seen_subcommand_from $data_commands" -a list -d "List datasets"
complete -c ifed -n "__fish_seen_subcommand_from data; and not __fish_seen_subcommand_from $data_commands" -a info -d "Show dataset info"
complete -c ifed -n "__fish_seen_subcommand_from data; and not __fish_seen_subcommand_from $data_commands" -a read -d "Read dataset records"

# data new
complete -c ifed -n "__fish_seen_subcommand_from new" -s n -l name -d "Output filename" -rF

# data store
complete -c ifed -n "__fish_seen_subcommand_from store" -s s -l store -d "Store directory" -F
complete -c ifed -n "__fish_seen_subcommand_from store" -l force -d "Overwrite existing store"
complete -c ifed -n "__fish_seen_subcommand_from store" -F

# data list/info/read (file args)
complete -c ifed -n "__fish_seen_subcommand_from list info read" -F

# data read
complete -c ifed -n "__fish_seen_subcommand_from read" -s n -l limit -d "Max records"

# browse
complete -c ifed -n "__fish_seen_subcommand_from browse" -l population -d "Population (hierarchical)"
complete -c ifed -n "__fish_seen_subcommand_from browse" -l version -d "Version range spec (e.g. 1.4.*)"
complete -c ifed -n "__fish_seen_subcommand_from browse" -l engine -d "Engine" -xa "pytorch kotlin"
complete -c ifed -n "__fish_seen_subcommand_from browse" -l gpu -d "Require GPU"
complete -c ifed -n "__fish_seen_subcommand_from browse" -l os -d "Operating system"
complete -c ifed -n "__fish_seen_subcommand_from browse" -l arch -d "Architecture"
complete -c ifed -n "__fish_seen_subcommand_from browse" -l runtime-version -d "Agent runtime version range"
complete -c ifed -n "__fish_seen_subcommand_from browse" -l dataset -d "Only agents holding this dataset"
complete -c ifed -n "__fish_seen_subcommand_from browse" -l describe -d "Also print selected schemas" -xa "plain kotlin pytorch"
complete -c ifed -n "__fish_seen_subcommand_from browse" -s s -l server -d "IFED server" -xa "stgn prod"

# server
complete -c ifed -n "__fish_seen_subcommand_from server" -s p -l port -d "HTTP port"
complete -c ifed -n "__fish_seen_subcommand_from server" -l work-dir -d "Working directory" -F
complete -c ifed -n "__fish_seen_subcommand_from server" -l debug -d "Enable debug logging"

# agent
complete -c ifed -n "__fish_seen_subcommand_from agent" -l population -d "Population name"
complete -c ifed -n "__fish_seen_subcommand_from agent" -l debug -d "Enable debug logging"
complete -c ifed -n "__fish_seen_subcommand_from agent" -s v -l version -d "Agent version"
complete -c ifed -n "__fish_seen_subcommand_from agent" -l share-log -d "Enable log sharing with server"
complete -c ifed -n "__fish_seen_subcommand_from agent" -l share-log-key -d "API key for log sharing"
complete -c ifed -n "__fish_seen_subcommand_from agent" -l share-log-level -d "Min log level to share" -xa "TRACE DEBUG INFO WARN ERROR"
complete -c ifed -n "__fish_seen_subcommand_from agent" -s s -l server -d "IFED server" -xa "stgn prod"
complete -c ifed -n "__fish_seen_subcommand_from agent" -F

# upgrade
complete -c ifed -n "__fish_seen_subcommand_from upgrade" -s f -l force -d "Force reinstall"
complete -c ifed -n "__fish_seen_subcommand_from upgrade" -s c -l channel -d "Upgrade channel"
complete -c ifed -n "__fish_seen_subcommand_from upgrade" -s V -l version -d "Version to install"

# completions
complete -c ifed -n "__fish_seen_subcommand_from completions" -l shell -d "Shell type" -xa "bash zsh fish"
complete -c ifed -n "__fish_seen_subcommand_from completions" -l print -d "Print to stdout"
