import { useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import {
  Alert,
  Button,
  Card,
  ConfigProvider,
  Layout,
  Modal,
  Popconfirm,
  Select,
  Space,
  Spin,
  Table,
  Tag,
  Typography,
  message,
} from 'antd';
import type { TableColumnsType } from 'antd';
import { CopyOutlined, DeleteOutlined, PlusOutlined } from '@ant-design/icons';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';

import { keys } from '@/api/queryKeys';
import { usePageTitle } from '@/hooks/usePageTitle';
import { useTheme } from '@/hooks/useTheme';
import AppSidebar from '@/layouts/AppSidebar';
import { ClipboardManager, HttpUtil, SizeFormatter } from '@/utils';
import { setMessageInstance } from '@/utils/messageBus';

interface WdttClient {
  email: string;
  link: string;
  status: string;
  expiryTime: number;
  down: number;
  up: number;
}

interface WdttStatus {
  installed: boolean;
  running: boolean;
  host: string;
  ports: string;
  activeConnections: number;
  clients: WdttClient[];
}

const JSON_HEADERS = { headers: { 'Content-Type': 'application/json' } } as const;

async function load<T>(url: string): Promise<T> {
  const msg = await HttpUtil.get<T>(url, undefined, { silent: true });
  if (!msg?.success || msg.obj == null) throw new Error(msg?.msg || 'Request failed');
  return msg.obj;
}

export default function WdttPage() {
  usePageTitle();
  const { t } = useTranslation();
  const { isDark, isUltra, antdThemeConfig } = useTheme();
  const queryClient = useQueryClient();
  const [messageApi, messageHolder] = message.useMessage();
  const [creating, setCreating] = useState(false);
  const [email, setEmail] = useState<string>();
  useEffect(() => {
    setMessageInstance(messageApi);
  }, [messageApi]);

  const status = useQuery({
    queryKey: keys.wdtt(),
    queryFn: () => load<WdttStatus>('/panel/api/wdtt/status'),
    refetchInterval: 15_000,
  });
  const all = useQuery({
    queryKey: [...keys.wdtt(), 'clients'],
    queryFn: () => load<{ email: string }[]>('/panel/api/clients/list'),
    enabled: creating,
  });

  const change = useMutation({
    mutationFn: ({ action, email }: { action: 'create' | 'del'; email: string }) =>
      HttpUtil.post(`/panel/api/wdtt/${action}`, { email }, JSON_HEADERS),
    onSuccess: (msg) => {
      if (!msg?.success) return;
      setCreating(false);
      setEmail(undefined);
      void queryClient.invalidateQueries({ queryKey: keys.wdtt() });
      void queryClient.invalidateQueries({ queryKey: keys.clients.root() });
    },
  });

  const data = status.data;
  const options = useMemo(() => {
    const taken = new Set(data?.clients.map((client) => client.email));
    return (all.data ?? [])
      .filter((client) => !taken.has(client.email))
      .map((client) => ({ value: client.email, label: client.email }));
  }, [all.data, data]);

  const columns: TableColumnsType<WdttClient> = [
    { title: t('pages.wdtt.client'), dataIndex: 'email' },
    {
      title: t('status'),
      render: (_, row) =>
        row.status === 'deactivated' || row.status === 'expired' ? (
          <Tag>{t('pages.wdtt.disabled')}</Tag>
        ) : (
          <Tag color="green">{t('pages.wdtt.active')}</Tag>
        ),
    },
    {
      title: t('pages.clients.expiryTime'),
      render: (_, row) =>
        row.expiryTime > 0
          ? new Date(row.expiryTime).toLocaleDateString()
          : t('pages.wdtt.unlimited'),
    },
    {
      title: '↓ / ↑',
      render: (_, row) =>
        `${SizeFormatter.sizeFormat(row.down)} / ${SizeFormatter.sizeFormat(row.up)}`,
    },
    {
      align: 'right',
      render: (_, row) => (
        <Space>
          <Button
            icon={<CopyOutlined aria-hidden />}
            aria-label={t('pages.wdtt.copy')}
            title={t('pages.wdtt.copy')}
            disabled={!row.link}
            onClick={async () => {
              if (await ClipboardManager.copyText(row.link)) messageApi.success(t('copied'));
            }}
          />
          <Popconfirm
            title={t('pages.wdtt.deleteTitle')}
            description={t('pages.wdtt.deleteText')}
            okText={t('delete')}
            cancelText={t('cancel')}
            onConfirm={() => change.mutate({ action: 'del', email: row.email })}
          >
            <Button danger icon={<DeleteOutlined aria-hidden />} aria-label={t('delete')} />
          </Popconfirm>
        </Space>
      ),
    },
  ];

  const pageClass = ['wdtt-page', isDark && 'is-dark', isUltra && 'is-ultra']
    .filter(Boolean)
    .join(' ');

  return (
    <ConfigProvider theme={antdThemeConfig}>
      {messageHolder}
      <Layout className={pageClass}>
        <AppSidebar />
        <Layout className="content-shell">
          <Layout.Content className="content-area">
            <Spin aria-live="off" spinning={status.isPending} delay={200}>
              <Card
                title={t('pages.wdtt.title')}
                extra={
                  <Button
                    type="primary"
                    icon={<PlusOutlined aria-hidden />}
                    disabled={!data?.running}
                    onClick={() => setCreating(true)}
                  >
                    {t('pages.wdtt.create')}
                  </Button>
                }
              >
                <Typography.Paragraph type="secondary">
                  {t('pages.wdtt.intro')}
                </Typography.Paragraph>
                {status.isError && (
                  <Alert type="error" showIcon title={(status.error as Error).message} />
                )}
                {data && !data.installed && (
                  <Alert
                    type="info"
                    showIcon
                    title={t('pages.wdtt.notInstalled')}
                    description={t('pages.wdtt.notInstalledHint')}
                  />
                )}
                {data?.installed && !data.running && (
                  <Alert type="warning" showIcon title={t('pages.wdtt.stopped')} />
                )}
                {data?.running && (
                  <>
                    <Typography.Paragraph>
                      {data.host} · {data.ports.split(',')[0]}/UDP · {t('pages.wdtt.connections')}:{' '}
                      {data.activeConnections}
                    </Typography.Paragraph>
                    <Table
                      rowKey="email"
                      size="middle"
                      columns={columns}
                      dataSource={data.clients}
                      scroll={{ x: 'max-content' }}
                      locale={{ emptyText: t('pages.wdtt.empty') }}
                      pagination={{ hideOnSinglePage: true, pageSize: 50 }}
                    />
                  </>
                )}
              </Card>
            </Spin>
          </Layout.Content>
        </Layout>
      </Layout>
      <Modal
        open={creating}
        title={t('pages.wdtt.create')}
        okText={t('create')}
        cancelText={t('cancel')}
        okButtonProps={{ disabled: !email, loading: change.isPending }}
        onCancel={() => setCreating(false)}
        onOk={() => email && change.mutate({ action: 'create', email })}
      >
        <Select
          showSearch
          style={{ width: '100%' }}
          placeholder={t('pages.wdtt.chooseClient')}
          aria-label={t('pages.wdtt.client')}
          loading={all.isFetching}
          options={options}
          value={email}
          onChange={setEmail}
          notFoundContent={t('pages.wdtt.allHave')}
        />
      </Modal>
    </ConfigProvider>
  );
}
