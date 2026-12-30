import { useEffect, useState } from 'react';
import { Brand } from '../brand';
import { Icon } from '../icons';
import {
  Button,
  Select,
  Input,
  Switch,
  ControlRow,
  Tabs,
  EmptyState,
  Tooltip,
  AnchoredMenu,
  ContextMenu,
  Drawer,
  ModalShell,
  Feedback,
  toast,
} from './index';
import './gallery.css';

const media = [
  { value: 'music', label: '音乐' },
  { value: 'podcasts', label: '播客' },
  { value: 'books', label: '书架' },
];
const sources = [
  { value: 'all', label: '全部音乐库' },
  { value: 'family', label: '家庭音乐库' },
  { value: 'archive', label: '典藏 · 现场录音与数字修复珍藏系列' },
  { value: 'offline', label: '暂不可用', disabled: true },
];

export default function Gallery() {
  const [library, choose] = useState('all');
  const [follow, toggle] = useState(true);
  const [view, activate] = useState('music');
  const [dialog, open] = useState(false);
  const [more, expand] = useState(false);
  const [queue, showQueue] = useState(false);
  const [theme, changeTheme] = useState(document.documentElement.dataset.theme ?? 'light');
  useEffect(() => {
    const root = document.documentElement;
    const observer = new MutationObserver(() => changeTheme(root.dataset.theme ?? 'light'));
    observer.observe(root, { attributes: true, attributeFilter: ['data-theme'] });
    return () => observer.disconnect();
  }, []);
  const actions = [
    { label: '下一首播放', run: () => toast('已排在下一首') },
    { label: '加入待播', run: () => showQueue(true) },
    { label: '编辑资料', run: () => open(true) },
  ];
  const title = media.find((item) => item.value === view)!.label;
  const footer = (
    <>
      <Button onClick={() => open(false)}>取消</Button>
      <Button
        variant="primary"
        onClick={() => {
          open(false);
          toast('已保存');
        }}
      >
        保存
      </Button>
    </>
  );
  return (
    <main className="ws-kit">
      <header className="flex items-center justify-between gap-4">
        <Brand />
        <Tabs
          label="配色"
          items={[
            { value: 'light', label: '浅色' },
            { value: 'dark', label: '深色' },
          ]}
          value={theme}
          onValueChange={(v) => {
            document.documentElement.dataset.theme = v;
          }}
        />
      </header>
      <div className="ws-kit-heading flex items-center justify-between gap-4">
        <h1>界面组件</h1>
        <div className="flex gap-2" aria-label="语义色板">
          {['text', 'muted', 'accent', 'accent-container', 'success', 'warning', 'danger'].map(
            (name) => (
              <i key={name} title={name} style={{ backgroundColor: 'var(--' + name + ')' }} />
            ),
          )}
        </div>
      </div>
      <div className="ws-kit-panels">
        <section>
          <h2>同行控件</h2>
          {(['sm', 'md', 'lg'] as const).map((size, i) => (
            <ControlRow key={size} size={size}>
              <span className="tnum text-muted">{['小', '中', '大'][i]}</span>
              <Input aria-label={'查找歌曲 ' + size} placeholder="查找歌曲" type="search" />
              <Select
                aria-label={'音乐库 ' + size}
                value={library}
                items={sources}
                onValueChange={choose}
              />
              <Button variant="primary" onClick={() => toast('已加入播放队列')}>
                <Icon name="add" />
                加入
              </Button>
            </ControlRow>
          ))}
          <ControlRow>
            <Switch aria-label="自动播放" checked={follow} onCheckedChange={toggle} />
            自动播放
            <Button disabled>不可用</Button>
            <Button loading>同步中</Button>
          </ControlRow>
        </section>
        <section>
          <h2>导航与浮层</h2>
          <Tabs label="媒体" value={view} onValueChange={activate} items={media} />
          <ControlRow>
            <Button onClick={() => open(true)}>编辑资料</Button>
            <Button onClick={() => showQueue(true)}>打开待播</Button>
            <AnchoredMenu label="更多操作" actions={actions}>
              <Button aria-label="更多操作" iconOnly>
                <Icon name="more" />
              </Button>
            </AnchoredMenu>
          </ControlRow>
          <ControlRow>
            <ContextMenu label="快捷操作" actions={actions}>
              <Button>在此右击 · {title}</Button>
            </ContextMenu>
            <Tooltip label="随机播放">
              <Button iconOnly aria-label="随机播放">
                <Icon name="shuffle" />
              </Button>
            </Tooltip>
            <Tooltip label="单曲循环">
              <Button iconOnly aria-label="单曲循环">
                <Icon name="repeatOne" />
              </Button>
            </Tooltip>
            <Button
              variant="ghost"
              onClick={() =>
                toast('已移出待播', { action: { label: '撤销', onClick: () => toast('已恢复') } })
              }
            >
              撤销提示
            </Button>
          </ControlRow>
        </section>
        <section className="ws-kit-states">
          <h2>内容状态</h2>
          <EmptyState title="暂无收藏" detail="收藏的歌曲会显示在这里。" />
          <EmptyState state="loading" title="正在读取书架…" detail="正在同步阅读进度。" />
          <EmptyState
            state="error"
            title="节目更新失败"
            detail="检查网络连接后重试。"
            action={
              <Button size="sm" onClick={() => toast('已重新连接')}>
                重试
              </Button>
            }
          />
          <EmptyState state="denied" title="只读音乐库" detail="联系库管理员申请添加权限。" />
        </section>
      </div>
      <ModalShell open={dialog} title="编辑资料" footer={footer} onClose={() => open(false)}>
        <div className="grid gap-4">
          <Input aria-label="歌名" data-initial-focus="" defaultValue="沿河而行" />
          <Select aria-label="目标音乐库" items={sources} value={library} onValueChange={choose} />
          <Button onClick={() => expand(true)}>查看历史</Button>
        </div>
        <ModalShell open={more} title="修改历史" onClose={() => expand(false)}>
          {Array.from({ length: 48 }, (_, i) => (
            <p key={i}>第 {48 - i} 版 · 更新专辑资料</p>
          ))}
        </ModalShell>
      </ModalShell>
      <Drawer open={queue} title="待播列表" onClose={() => showQueue(false)}>
        <EmptyState title="待播列表为空" detail="从曲库选择一首歌曲。" />
      </Drawer>
      <Feedback position="bottom-center" />
    </main>
  );
}
