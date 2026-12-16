// Generate golden fixture runtime 1014057 (CheckMetadataHash) utk unit test
// app: payload yang SAMA PERSIS dgn yang diterima node live (terbukti lewat
// author_submitExtrinsic → 'Invalid Transaction' = decode OK, sig dummy saja
// yang salah). Format = format BARU app v1.17.6.
const { Keyring } = require('@polkadot/keyring');
const { cryptoWaitReady } = require('@polkadot/util-crypto');
const fs = require('fs');

const SPEC = 1014057, TXV = 2, NONCE = 0, TIP = 0;
const GENESIS = '918abd58fb16306b30ef3886514cfaebffecb4de43e82b6f8ec4795c43cfd800';
const u32le = (n) => Buffer.from([n & 255, (n >> 8) & 255, (n >> 16) & 255, n >>> 24]);
const DEST = '5CobUF3tZbKtsR3kwuHPDUQ1hBPXZcCzXwb8YWKqHPCQWqeW'; // sama dgn golden lama
const AMOUNT_WEI = '580000000000000000'; // 0.58 FLOP — sama dgn golden lama

(async () => {
  await cryptoWaitReady();
  const kr = new Keyring({ type: 'sr25519' });
  const src = kr.addFromUri('//GoldenSrc1014057');
  const { decodeAddress } = require('@polkadot/util-crypto');
  const destPub = decodeAddress(DEST);

  // compact big u128 (0.58e18 > 2^30)
  const be = Buffer.from(BigInt(AMOUNT_WEI).toString(16).padStart(2, '0'), 'hex');
  const le = Buffer.from(be).reverse();
  const first = ((le.length - 4) << 2) | 3;
  const call = Buffer.concat([
    Buffer.from([4, 3, 0]), Buffer.from(destPub), Buffer.from([first]), le,
  ]);

  const nonceC = Buffer.from([NONCE << 2]); // compact single
  const tipC = Buffer.from([0]);
  const payload = Buffer.concat([
    call, Buffer.from([0]), nonceC, tipC, Buffer.from([0]), // mode 00 CMH
    u32le(SPEC), u32le(TXV),
    Buffer.from(GENESIS, 'hex'), Buffer.from(GENESIS, 'hex'),
    Buffer.from([0]), // tail 00 CMH
  ]);
  const sig = src.sign(payload);
  const ext = Buffer.concat([
    Buffer.from([0x84]), Buffer.from([0]), Buffer.from(src.publicKey),
    Buffer.from([0x01]), Buffer.from(sig),
    Buffer.from([0]), nonceC, tipC, Buffer.from([0]), // mode 00 di extra
    call,
  ]);
  // length-prefix compact (wajib runtime 1014057 saat submit; polkadot-js
  // juga memprefiks). extSubmitHex = yang dikirim ke author_submitExtrinsic.
  function compactLen(n) { if (n < 64) return Buffer.from([n<<2]); if (n < 16384) { const v=(n<<2)|1; return Buffer.from([v&255,(v>>8)&255]); } const v=(n<<2)|2; return Buffer.from([v&255,(v>>8)&255,(v>>16)&255,(v>>24)&255]); }
  const extSubmit = Buffer.concat([compactLen(ext.length), ext]);

  const out = {
    palletIdx: 4, tkaIdx: 3, specVersion: SPEC, txVersion: TXV, nonce: NONCE, tip: TIP,
    srcAddress: src.address, destAddress: DEST, amountWei: AMOUNT_WEI,
    callHex: call.toString('hex'),
    payloadHex: payload.toString('hex'),
    extHex: ext.toString('hex'),
    extSubmitHex: extSubmit.toString('hex'),
    note: 'runtime 1014057: CheckMetadataHash disabled (mode 00 + tail 00) + compact length-prefix saat submit. Diverifikasi DITERIMA node live via author_submitExtrinsic (Invalid Transaction utk sig dummy vs wasm trap utk format lama). Generator: scripts/gen-golden-1014057.js.',
  };
  fs.writeFileSync('/tmp/golden_transfer_1014057.json', JSON.stringify(out, null, 2));
  console.log('payload len:', payload.length, 'B | ext len:', ext.length, 'B');
  console.log('srcAddress:', src.address);
  console.log('OK → /tmp/golden_transfer_1014057.json');
})();
