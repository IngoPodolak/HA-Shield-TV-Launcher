const fs = require('fs'), f = 'avatar/desktop/test/fake.js', s = fs.readFileSync(f, 'utf8'), k = "    if (m.type === 'auth') return";
fs.writeFileSync(f, s.replace(k, () => "    if (m.type === 'avatar/playing') require('fs').appendFileSync('/tmp/playing.log', JSON.stringify(m) + String.fromCharCode(10));\n" + k));
