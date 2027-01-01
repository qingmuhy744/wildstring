import { useEffect, useState } from 'react';
import { Brand } from '../brand';
import { Icon } from '../icons';
import {
  Artwork,
  BookCoverCard,
  BrowseShell,
  ControlStrip,
  DetailHeroShell,
  FilterPill,
  MediaCard,
  PageHeader,
  ProfileFootprintCard,
  SectionHeader,
  SegmentedControl,
  TwoPaneSplitShell,
  Button,
  HoldButton,
  confirmAction,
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
  Progress,
  Spinner,
  Slider,
  Feedback,
  toast,
} from './index';
import './gallery.css';

const squareCover =
  'data:image/svg+xml,' +
  encodeURIComponent(
    '<svg xmlns="http://www.w3.org/2000/svg" width="180" height="180"><rect width="180" height="180" fill="steelblue"/><circle cx="90" cy="90" r="31" fill="aliceblue"/><path d="M4 144Q55 96 105 145T176 130" stroke="white" stroke-width="4" fill="none"/></svg>',
  );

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

const bookSources = [
  { value: 'all', label: '全部书库' },
  { value: 'family', label: '家庭书库' },
];

export default function Gallery() {
  const [stress, setStress] = useState(false);
  const [deletions, setDeletions] = useState(0);
  const [mode, setMode] = useState('books');
  const [library, choose] = useState('all');
  const [bookLibrary, chooseBookLibrary] = useState('all');
  const [query, restartQuery] = useState(0);
  const [fontSize, setFontSize] = useState(20);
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
        <section aria-label="任务进度">
          <h2>任务进度</h2>
          <div className="flex items-center justify-between tnum">
            <span>上传音乐</span>
            <span>12 / 20</span>
          </div>
          <Progress label="音乐上传进度" value={12} max={20} />
          <div className="flex items-center justify-between gap-2">
            <span className="flex items-center gap-2">
              <Spinner size={18} />
              正在查找歌词
            </span>
            <Button size="sm" onClick={() => restartQuery(query + 1)}>
              重新查找
            </Button>
          </div>
          <Progress key={query} label="查找歌词" delayed />
        </section>
        <section aria-label="数值调整">
          <h2>数值调整</h2>
          <ControlRow>
            阅读字号
            <Slider
              aria-label="阅读字号"
              min={12}
              max={28}
              value={fontSize}
              onChange={(event) => setFontSize(event.currentTarget.valueAsNumber)}
            />
            <span className="tnum">{fontSize} px</span>
          </ControlRow>
          <ControlRow>
            <label htmlFor="kit-limit">每页条数</label>
            <Input id="kit-limit" type="number" min={1} defaultValue={20} />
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
      <div className="ws-kit-media">
        <section aria-label="品牌与默认封面">
          <SectionHeader title="品牌与默认封面" action={<Brand />} />
          <div className="ws-kit-covers">
            <MediaCard artwork={<Artwork kind="favorite" entityId="favorites" />}>我喜欢</MediaCard>
            <MediaCard artwork={<Artwork entityId="album-5" />}>专辑</MediaCard>
            <MediaCard artwork={<Artwork kind="playlist" entityId="playlist-1" />}>歌单</MediaCard>
            <MediaCard artwork={<Artwork kind="podcast" entityId="podcast-2" />}>播客</MediaCard>
            <MediaCard>
              <BookCoverCard entityId="ebook-1" audiobook={false} />
              电子书
            </MediaCard>
            <MediaCard>
              <BookCoverCard entityId="audio-2" audiobook />
              有声书
            </MediaCard>
          </div>
        </section>
        <BrowseShell
          header={
            <PageHeader
              title="书架"
              search={<Input aria-label="搜索书名" placeholder="搜索书名" />}
              action={<Button onClick={() => toast('已选择电子书')}>上传电子书</Button>}
            />
          }
          controls={
            <ControlStrip
              filters={
                <FilterPill
                  aria-label="书库"
                  value={bookLibrary}
                  onValueChange={chooseBookLibrary}
                  items={bookSources}
                />
              }
            >
              <SegmentedControl
                label="书架视图"
                value={mode}
                onValueChange={setMode}
                items={[
                  { value: 'books', label: '书目' },
                  { value: 'notes', label: '笔记' },
                ]}
              />
            </ControlStrip>
          }
        >
          {mode === 'notes' ? (
            <EmptyState title="暂无笔记" />
          ) : (
            <div className="ws-kit-covers">
              <MediaCard>
                <BookCoverCard entityId="ebook-3" audiobook={false} progress={0.4} />
                雨巷手记
              </MediaCard>
              <MediaCard>
                <BookCoverCard entityId="audio-2" audiobook progress={0.63} src={squareCover} />
                海岸的四季
              </MediaCard>
            </div>
          )}
        </BrowseShell>
        <TwoPaneSplitShell sidebar={<SectionHeader title="我的关注" count="12" />}>
          <DetailHeroShell
            title="河畔散步"
            artworkId="podcast-2"
            cover={<Artwork kind="podcast" entityId="podcast-2" src={squareCover} />}
            action={
              <Button variant="primary" onClick={() => toast('已加入待播')}>
                加入待播
              </Button>
            }
          >
            <span className="text-muted">第 16 集 · 夏夜来信</span>
          </DetailHeroShell>
        </TwoPaneSplitShell>
        <ProfileFootprintCard
          avatar={<Icon name="artist" />}
          name="林间来信"
          items={['最近听过', '离线保存', '收听统计'].map((label, i) => ({
            label,
            value: ['12', '5', '3.4 h'][i],
            onClick: () => toast(label),
          }))}
        />
      </div>
      <section aria-label="删除保护">
        <h2>删除保护</h2>
        <ControlRow>
          <Switch aria-label="极端数据" checked={stress} onCheckedChange={setStress} />
          {stress ? '极端数据' : '示例数据'}
          <HoldButton onConfirm={() => setDeletions((n) => n + 1)}>按住删除</HoldButton>
          <output>{deletions}</output>
          <Button
            onClick={() =>
              void confirmAction(
                stress
                  ? '删除图书馆联合编目委员会现场录音修复小组的共享资料库？\nhttps://archive.example.org/recordings/' +
                      'international-concert-restoration-collection-'.repeat(6) +
                      '2026/master'
                  : '删除家庭音乐库？',
              )
            }
          >
            删除资料库
          </Button>
        </ControlRow>
      </section>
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
