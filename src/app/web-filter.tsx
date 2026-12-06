import { useState } from 'react';
import { View, StyleSheet } from 'react-native';
import { Feather } from '@expo/vector-icons';

import { Button, Card, DataNote, Field, Header, IconBadge, IconButton, Row, Screen, SectionLabel, SegmentedControl, Text, TextField, Toggle } from '@/components/ui';
import { useStore } from '@/state/store';
import { spacing, useTheme } from '@/theme';

import { useLink } from '@/sync/link';
import { setFamilyAdultSites, setFamilySafeSearch, useFamilySafeSearch } from '@/sync/safeSearch';

interface Cat {
  id: string;
  label: string;
  icon: keyof typeof Feather.glyphMap;
  color: string;
  blocked: boolean;
}

const INITIAL: Cat[] = [
  { id: 'adult', label: 'Adult content', icon: 'eye-off', color: '#FB4A4A', blocked: true },
  { id: 'violence', label: 'Violence', icon: 'alert-octagon', color: '#F59E0B', blocked: true },
  { id: 'gambling', label: 'Gambling', icon: 'dollar-sign', color: '#EC4899', blocked: true },
  { id: 'social', label: 'Social networks', icon: 'share-2', color: '#2E8BFF', blocked: false },
  { id: 'games', label: 'Online games', icon: 'target', color: '#8B5CF6', blocked: false },
  { id: 'shopping', label: 'Shopping', icon: 'shopping-bag', color: '#12B5A6', blocked: false },
  { id: 'news', label: 'News', icon: 'file-text', color: '#6366F1', blocked: false },
];

const plural = (n: number, one: string, many: string) => `${n} ${n === 1 ? one : many}`;
const siteCount = (n: number) => (n === 0 ? 'No sites yet' : plural(n, 'site', 'sites'));

export default function WebFilter() {
  const { colors } = useTheme();
  const { sites, live } = useStore();
  const [cats, setCats] = useState(INITIAL);
  const [safeSearch, setSafeSearch] = useState(true);
  const [safeMode, setSafeMode] = useState(true);
  const blockedCount = cats.filter((c) => c.blocked).length;
  const blockedSites = sites.filter((s) => s.list === 'blocked').length;

  const toggle = (id: string) => setCats((p) => p.map((c) => (c.id === id ? { ...c, blocked: !c.blocked } : c)));

  return (
    <Screen>
      <Header back title="Web & Content Filter" />
      <DataNote about="demo" />

      <Card style={{ flexDirection: 'row', alignItems: 'center', gap: spacing.md, marginBottom: spacing.xl }}>
        <IconBadge name="shield" color={colors.success} size={48} />
        <View style={{ flex: 1 }}>
          <Text variant="title">{live ? 'Your family’s web rules' : 'Protection is on'}</Text>
          <Text variant="small" tone="muted">
            {live ? `${siteCount(blockedSites)} on the managed Chrome blocklist` : `${plural(blockedCount, 'category', 'categories')} and ${plural(blockedSites, 'site', 'sites')} blocked`}
          </Text>
        </View>
        {live ? null : (
          <View style={[styles.pill, { backgroundColor: colors.successSoft }]}>
            <Text variant="tiny" color={colors.success}>
              ACTIVE
            </Text>
          </View>
        )}
      </Card>

      {live && <ManagedSearch />}
      {!live && <><SectionLabel>Safety</SectionLabel>
      <Card padded={false} style={{ paddingHorizontal: spacing.lg, marginBottom: spacing.xl }}>
        <Row title="Safe Search" subtitle="Filter explicit results in search" icon="search" iconColor={colors.primary} chevron={false} right={<Toggle value={safeSearch} onChange={setSafeSearch} />} />
        <Row title="Safe Browsing mode" subtitle="Force restricted mode on sites" icon="lock" iconColor={colors.info} chevron={false} right={<Toggle value={safeMode} onChange={setSafeMode} />} />
      </Card>

      <SectionLabel>Blocked categories</SectionLabel>
      <Card padded={false} style={{ paddingHorizontal: spacing.lg, marginBottom: spacing.xl }}>
        {cats.map((c) => (
          <Row
            key={c.id}
            title={c.label}
            icon={c.icon}
            iconColor={c.color}
            chevron={false}
            right={<Toggle value={c.blocked} onChange={() => toggle(c.id)} />}
          />
        ))}
      </Card>

      </>}
      <SectionLabel>Specific sites</SectionLabel>
      <SiteEditor />
    </Screen>
  );
}

const styles = StyleSheet.create({
  siteRow: { flexDirection: 'row', alignItems: 'center', gap: spacing.sm, paddingVertical: 6 },
  siteHost: { flex: 1 },
  pill: { paddingHorizontal: 10, paddingVertical: 5, borderRadius: 999 },
});

function ManagedSearch() {
  const { familyId, role } = useLink();
  const catalog = useFamilySafeSearch(familyId ?? null, 'adultSites');
  const state = useFamilySafeSearch(familyId ?? null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  async function save(value: boolean, adultSites = false) {
    if (!familyId || role !== 'parent' || busy) return;
    setBusy(true);
    setError('');
    try { await (adultSites ? setFamilyAdultSites : setFamilySafeSearch)(familyId, value); }
    catch { setError('Unable to save this web policy. Check your connection and family access.'); }
    finally { setBusy(false); }
  }
  return <Card><Row title="Google Safe Search" subtitle="Applies to Google searches in stable Chrome on enrolled Android phones." icon="search" chevron={false}
    right={<Toggle value={state?.value ?? false} disabled={state?.value == null || busy || role !== 'parent'} onChange={save} />} />
    <Row title="Adult website blocker" subtitle="Block domains in the bundled adult-site catalog in managed Chrome. Your family’s explicit site exceptions apply." icon="shield" chevron={false}
      right={<Toggle value={catalog?.value ?? false} disabled={catalog?.value == null || busy || role !== 'parent'} onChange={value => save(value, true)} />} />
    {catalog?.error || state?.error || error ? <Text accessibilityLiveRegion="polite">{error || 'Unable to load the family search policy.'}</Text> : null}
  </Card>;
}

/**
 * The site list, inline (its own screen was demolished): add a host to the blocklist or the
 * always-allowed list, and remove one in place. Hosts are normalised before they are saved.
 */
function SiteEditor() {
  const { colors } = useTheme();
  const { sites, addSite, removeSite } = useStore();
  const [host, setHost] = useState('');
  const [list, setList] = useState<'blocked' | 'allowed'>('blocked');
  const [tried, setTried] = useState(false);

  const trimmed = host.trim().toLowerCase();
  const clean = trimmed.replace(/^https?:\/\//, '').replace(/[/?#].*$/, '');
  const valid = /^[-a-z0-9]+(\.[-a-z0-9]+)*\.[a-z]{2,}$/.test(clean);

  function save() {
    setTried(true);
    if (!valid) return;
    addSite(clean, list);
    setHost('');
    setTried(false);
  }

  const blocked = sites.filter((s) => s.list === 'blocked');
  const allowed = sites.filter((s) => s.list === 'allowed');

  return (
    <Card style={{ marginBottom: spacing.xl, gap: spacing.sm }}>
      <SegmentedControl
        options={['Block', 'Allow']}
        value={list === 'blocked' ? 'Block' : 'Allow'}
        onChange={(value) => setList(value === 'Allow' ? 'allowed' : 'blocked')}
        accessibilityLabel="Add this site to"
      />
      <Field label="Site address" error={tried && !valid ? 'Enter a full address, like example.com' : undefined}>
        <TextField
          value={host}
          onChangeText={setHost}
          placeholder="example.com"
          autoCapitalize="none"
          autoCorrect={false}
          keyboardType="url"
          returnKeyType="done"
          onSubmitEditing={save}
          accessibilityLabel="Site address"
        />
      </Field>
      <Button label={list === 'blocked' ? 'Block this site' : 'Always allow this site'} icon="plus" onPress={save} />

      <SectionLabel style={{ marginTop: spacing.md }}>{`Blocked · ${siteCount(blockedSitesOf(sites))}`}</SectionLabel>
      {blocked.length === 0 ? (
        <Text variant="small" tone="muted">
          Nothing blocked by hand yet.
        </Text>
      ) : (
        blocked.map((site) => (
          <View key={site.id} style={styles.siteRow}>
            <Feather name="x-circle" size={16} color={colors.danger} />
            <Text variant="small" style={styles.siteHost} numberOfLines={1}>
              {site.host}
            </Text>
            <IconButton icon="trash-2" tone="danger" label={`Stop blocking ${site.host}`} onPress={() => removeSite(site.id)} />
          </View>
        ))
      )}

      <SectionLabel style={{ marginTop: spacing.md }}>{`Always allowed · ${siteCount(allowedSitesOf(sites))}`}</SectionLabel>
      {allowed.length === 0 ? (
        <Text variant="small" tone="muted">
          No site is excepted yet.
        </Text>
      ) : (
        allowed.map((site) => (
          <View key={site.id} style={styles.siteRow}>
            <Feather name="check-circle" size={16} color={colors.success} />
            <Text variant="small" style={styles.siteHost} numberOfLines={1}>
              {site.host}
            </Text>
            <IconButton icon="trash-2" tone="danger" label={`Remove ${site.host} from the allowed list`} onPress={() => removeSite(site.id)} />
          </View>
        ))
      )}
    </Card>
  );
}

const blockedSitesOf = (list: { list: string }[]) => list.filter((s) => s.list === 'blocked').length;
const allowedSitesOf = (list: { list: string }[]) => list.filter((s) => s.list === 'allowed').length;
