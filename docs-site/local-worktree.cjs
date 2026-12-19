const fs = require('node:fs')
const path = require('node:path')

module.exports.register = function () {
  this.on('playbookBuilt', ({ playbook }) => {
    const root = path.resolve(__dirname, '..')
    const marker = path.join(root, '.git')
    if (!fs.statSync(marker).isFile()) return

    const gitdir = path.resolve(root, fs.readFileSync(marker, 'utf8').trim().replace(/^gitdir: /, ''))
    const common = path.resolve(gitdir, fs.readFileSync(path.join(gitdir, 'commondir'), 'utf8').trim())
    const head = fs.readFileSync(path.join(gitdir, 'HEAD'), 'utf8').trim()
    if (!head.startsWith('ref: refs/heads/')) {
      throw new Error('Local Antora preview in a linked worktree requires a checked-out branch')
    }
    const source = playbook.content.sources.find((entry) => entry.url === '.')
    source.url = path.dirname(common)
    source.branches = head.slice('ref: refs/heads/'.length)
  })
}
