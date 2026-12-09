/*!
 * 测试用 LX 插件 —— 只用来验证协议桥接，不做真实解析
 */
const { EVENT_NAMES, request, on, send } = globalThis.lx;

// 声明支持的音源
const sources = {
  test: {
    name: '验证源',
    type: 'music',
    actions: ['musicUrl'],
    qualitys: ['128k'],
  },
};

function search(keyword) {
  return [
    { songmid: 'test123', name: keyword + ' 示例', singer: '验证歌手', albumName: '验证专辑', interval: '03:45' },
    { songmid: 'test456', name: keyword + ' 第二首', singer: '验证歌手', albumName: '验证专辑', interval: '04:10' },
  ];
}

function musicUrl(info) {
  // 真实场景这里会 request 第三方接口；验证阶段直接返回固定地址
  return 'https://example.com/' + (info.musicInfo && info.musicInfo.songmid) + '.mp3';
}

on(EVENT_NAMES.request, ({ source, action, info }) => {
  if (source !== 'test') throw new Error('不支持的音源: ' + source);
  if (action === 'search') return search(info.keyword);
  if (action === 'musicUrl') return musicUrl(info);
  throw new Error('不支持的操作: ' + action);
});

send(EVENT_NAMES.inited, {
  openDevTools: false,
  sources,
});
