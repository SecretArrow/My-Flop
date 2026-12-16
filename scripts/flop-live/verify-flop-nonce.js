// Pemisahan variabel: sekarang kedua format dikirim dgn signer/nonce SAMA
// (duplikat → "temporarily banned"). Kirim LAMA sekali & BARU sekali saja,
// dgn signer BERBEDA (//Alice vs //Bob) supaya tidak saling menimpa ban.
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

(async () => {
  const ws = new WebSocket('wss://testnet.flop.network');
  await new Promise(r => ws.once('open', r));
  const rt = await rpcRaw(ws, 'state_getRuntimeVersion', [], 1);
  const spec = rt.result.specVersion, txv = rt.result.transactionVersion;
  console.log('spec', spec);

  const ALICE_PUB = Buffer.from('d43593c715fdd31c61141abd04a99fd6822c8558854ccde39a5684e7a56da27d', 'hex');
  const BOB_PUB = Buffer.from('8eaf04151687736326c9fea17e25fc5287613693c912909cb226aa4794f26a48', 'hex');
  const SIG = Buffer.alloc(64, 0xAB);

  const callBytes = (pub, v0) => {
    const be = Buffer.from(BigInt(v0).toString(16).padStart(2, '0'), 'hex').reverse();
    const first = ((be.length - 4) << 2) | 3;
    return Buffer.concat([Buffer.from('040300', 'hex'), pub, Buffer.from([first]), be]);
  };
  const nonceOf = async (addr, id) => parseInt((await rpcRaw(ws, 'system_accountNextIndex', [addr], id)).result, 16);
  const nA = await nonceOf('5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY', 3);
  const nB = await nonceOf('5FHneW46xGXgs5mUiveU4sbTyGBzmstUspZC92UhjJM694tyr', 4);
  console.log('nonce Alice:', nA, '| nonce Bob:', nB);

  // LAMA dgn Alice; BARU dgn Bob (amount beda juga utk hash unik)
  const cA = callBytes(ALICE_PUB, 1111111111111111111n);
  const cB = callBytes(BOB_PUB, 2222222222222222222n);
  const extOld = Buffer.concat([Buffer.from('84','hex'), Buffer.from('00','hex'), ALICE_PUB, Buffer.from('01','hex'), SIG, Buffer.from('00','hex'), Buffer.from([nA<<2]), Buffer.from('00','hex'), cA]);
  const extNew = Buffer.concat([Buffer.from('84','hex'), Buffer.from('00','hex'), BOB_PUB, Buffer.from('01','hex'), SIG, Buffer.from('00','hex'), Buffer.from([nB<<2]), Buffer.from('0000','hex'), cB]);

  const r1 = await rpcRaw(ws, 'author_submitExtrinsic', ['0x' + extOld.toString('hex')], 11);
  console.log('LAMA (Alice, era|nonce|tip)    →', r1.error ? r1.error.message.split('\n')[0].slice(0, 110) : 'DITERIMA?! ' + r1.result);
  await new Promise(res => setTimeout(res, 2000));
  const r2 = await rpcRaw(ws, 'author_submitExtrinsic', ['0x' + extNew.toString('hex')], 12);
  console.log('BARU (Bob, +mode00)            →', r2.error ? r2.error.message.split('\n')[0].slice(0, 110) : 'DITERIMA?! ' + r2.result);
  ws.close();
})().catch(e => { console.error('ERR', e.message); process.exit(1); });
