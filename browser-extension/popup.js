function refresh(updateFields = true) {
  chrome.runtime.sendMessage({ type: 'POPUP_GET_STATE' }, (res) => {
    if (!res) return;
    const statusBox = document.getElementById('statusBox');
    if (res.connected) {
      statusBox.textContent = `● 已连接 Java 桌面端 (端口 ${res.wsPort})`;
      statusBox.className = 'status online';
    } else {
      statusBox.textContent = res.pairingFailed ? '● 配对失败，请检查密钥'
        : res.paired ? `● 未连接 Java 桌面端 (端口 ${res.wsPort})` : '● 请先配对桌面端';
      statusBox.className = 'status offline';
    }
    if (updateFields) {
      document.getElementById('portInput').value = res.wsPort;
      document.getElementById('pairingKey').placeholder = res.paired ? '已保存密钥，留空可保留' : '从桌面设置复制配对密钥';
    }
    const tabTitle = document.getElementById('tabTitle');
    if (res.manuallyPinnedTabId != null) {
      const binding = res.quizBound ? '已绑定课程' : '已绑定监控，重新绑定可授权自动答题';
      tabTitle.textContent = `[${binding}] ${res.monitoredTabTitle || 'Tab #' + res.manuallyPinnedTabId}`;
    } else if (res.monitoredTabTitle) {
      tabTitle.textContent = `[自动识别] ${res.monitoredTabTitle}`;
    } else {
      tabTitle.textContent = '尚未检测到课程视频标签页';
    }
  });
}

document.getElementById('pinBtn').addEventListener('click', () => {
  chrome.runtime.sendMessage({ type: 'POPUP_PIN_CURRENT_TAB' }, () => refresh());
});

document.getElementById('unpinBtn').addEventListener('click', () => {
  chrome.runtime.sendMessage({ type: 'POPUP_UNPIN_TAB' }, () => refresh());
});

document.getElementById('savePortBtn').addEventListener('click', () => {
  const port = Number(document.getElementById('portInput').value);
  const field = document.getElementById('pairingKey');
  const pairingKey = field.value.trim().toLowerCase();
  const error = document.getElementById('connectionError');
  chrome.runtime.sendMessage({ type: 'POPUP_SET_CONNECTION', port, pairingKey }, (response) => {
    if (chrome.runtime.lastError || !response?.ok) {
      error.textContent = '请输入桌面端配对密钥和 1024～65535 之间的整数端口。';
      return;
    }
    field.value = '';
    error.textContent = '';
    refresh();
  });
});

refresh();
setInterval(() => refresh(false), 1000);
