# ifed
Federated Compute platform, built from scratch

# Development
## Strategy
- FCP will be fully rebuilt during the time, so there is no need to form it as 3p-dependency: we won't update it with github sync
## Dependencies
### Patch explanation
- Differential privacy dependency is built as git subtree, because our code needs subfoler module (cc) and not the root one. Selected approach is make a subtree from the repo and use local_path_override on it.

### Manage
1. See dependency sources: `git remote -v`
2. See dependency commit:  `git log --grep="git-subtree-split:" --pretty=fuller`
3. Change the commit: `git subtree pull --prefix=3p/<path> <upstream> <commit-hash> --squash`
4. Remove dependency: `git remote remove old_upstream`
5. Add dependency upstream:
```
$ git remote add new_upstream <new-remote-url>
$ git fetch new_upstream;
$ git subtree add --prefix=3p/<path> <name> <commit-hash> --squash
```
