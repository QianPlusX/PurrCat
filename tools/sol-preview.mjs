// Standalone offline reference. It contains no application state or device permissions.
import {readFileSync, writeFileSync, mkdirSync} from 'node:fs'
import {resolve, dirname} from 'node:path'
import {fileURLToPath} from 'node:url'

const root = fileURLToPath(new URL('../',import.meta.url))
const read = name => readFileSync(resolve(root,name),'utf8')
const web = name => read('sol-core/web/'+name)
const data = file => JSON.stringify(JSON.parse(read(file))).replaceAll('<','\\u003c')
const css = web('sol.css') + web('shell.css') + web('components.css')
const js = [
  'const catalog=' + data('docs/design/component-registry.json'),
  'const system=' + data('sol-core/system.json'),
  web('clipboard.mjs').replace(/^export /m,''),
  web('sol.mjs').replace(/^import .*$/gm,'').replace(/^export /gm,''),
  web('components.mjs').replace(/^import .*$/gm,'').replace(/^export /gm,''),
  web('shell.mjs').replace(/^import .*$/gm,'').replace(/^const catalog = .*$/m,'')
].join('\n')
if (/<\/script/i.test(js) || /<\/style/i.test(css)) throw Error('Unsafe inline asset')
const file = resolve(process.argv[2] || resolve(root,'app/build/reports/design/Sol.html'))
mkdirSync(dirname(file), {recursive:true})
writeFileSync(file,web('index.html')
  .replace(/(?:<link rel="stylesheet"[^>]+>\s*)+/,()=>'<style>'+css+'</style>')
  .replace('<script type="module" src="shell.mjs"></script>',()=>'<script type="module">'+js+'</script>'))
console.log(file)
