// Konfirmasi final format + cek devnet:
// 1. Submit fresh-amount (hash baru, lolos dari ban pool) dgn format BARU
//    → harus "Invalid Transaction" (bukan trap) = format DITERIMA runtime.
// 2. Cek runtime & signedExtensions DEVNET (app preset devnet juga ada —
//    kalau devnet belum punya CheckMetadataHash, fix harus ADAPTIF per node).
const WebSocket = require('ws');

async function rpcRaw(ws, method, params, id) {
  return new Promise((resolve) => {
    const onMsg = (data) => {
      try { const d = JSON.parse(data.toString()); if (d.id === id) { ws.off('message', onMsg); resolve(d); } } catch {}
    };
    ws.on('message', onMsg);
    ws.send(JSON.stringify({ jsonrpc: '2.0', id, method, params }));
  });
}

const u32le = (n) => Buffer.from([n & 255, (n >> 8) & 255, (n >> 16) & 255, (n >>> 24) & 255]);
// pubkey dummy 32B (format saja yang diuji, sig dummy)
const PUB = Buffer.alloc(32, 0xCD);
const SIG = Buffer.alloc(64, 0xAB);
// call: 0403 + MultiAddress::Id(0x00+pub32) + compact(1e9+nonce unik)
function callBytes(amountWei) {
  // compact single/multi: 1e9 < 2^30 → 4-byte mode
  const v = BigInt(amountWei);
  const enc = (v << 2n) | 2n;
  const b = Buffer.alloc(4);
  b.writeUInt32LE(Number(enc));
  return Buffer.concat([Buffer.from('040300', 'hex'), PUB, b]);
}

async function main() {
  // --- devnet: runtime & ekstensi ---
  const wsd = new WebSocket('wss://rpc.devnet.flop.network');
  await new Promise(r => wsd.once('open', r));
  const rtd = await rpcRaw(wsd, 'state_getRuntimeVersion', [], 1);
  console.log('DEVNET spec:', rtd.result.specVersion, 'txv:', rtd.result.transactionVersion);
  const md = await rpcRaw(wsd, 'state_getMetadata', [], 2);
  const meta = md.result || '';
  const hasCmh = Buffer.from('CheckMetadataHash', 'ascii').toString('hex') ===
    [...'CheckMetadataHash'].map(c => c.charCodeAt(0).toString(16).padStart(2, '0')).join('');
  // cari ascii "CheckMetadataHash" dalam hex metadata (nama ekstensi tersimpan plain)
  const needle = Buffer.from('CheckMetadataHash').toString('hex');
  console.log('DEVNET metadata punya CheckMetadataHash:', meta.includes(needle));
  wsd.close();

  // --- testnet: fresh amount lolos ban ---
  const wst = new WebSocket('wss://testnet.flop.network');
  await new Promise(r => wst.once('open', r));
  const rtt = await rpcRaw(wst, 'state_getRuntimeVersion', [], 1);
  const spec = rtt.result.specVersion, txv = rtt.result.transactionVersion;
  const gh = await rpcRaw(wst, 'chain_getBlockHash', ['0'], 2);
  const genesis = Buffer.from(gh.result.slice(2), 'hex');
  console.log('TESTNET spec:', spec);

  const call = callBytes(1000000000n + BigInt(Date.now() % 1000)); // amount unik → hash segar
  const extOld = Buffer.concat([Buffer.from('84', 'hex'), Buffer.from('00', 'hex'), PUB, Buffer.from('01', 'hex'), SIG, Buffer.from('000000', 'hex'), call]);
  const extNew = Buffer.concat([Buffer.from('84', 'hex'), Buffer.from('00', 'hex'), PUB, Buffer.from('01', 'hex'), SIG, Buffer.from('00000000', 'hex'), call]);
  for (const [name, ext] of [['LAMA (era|nonce|tip)     ', extOld], ['BARU (+mode byte 00)      ', extNew]]) {
    const r = await rpcRaw(wst, 'author_submitExtrinsic', ['0x' + ext.toString('hex')], 10 + Math.random() * 1000 | 0);
    console.log(`${name} → ${r.error ? r.error.message.split('\n')[0].slice(0, 110) : 'DITERIMA?! ' + r.result}`);
  }
  wst.close();
}
main().catch(e => { console.error('ERR', e.message); process.exit(1); });
