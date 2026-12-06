import { useEffect, useState } from 'react';
import { collection, onSnapshot, query, where } from 'firebase/firestore';
import { router } from 'expo-router';

import { Button, Text } from '@/components/ui';
import { InlineConfirm } from '@/components/ui/FormParts';
import { deleteProfile, finishProfileDeletion } from '@/sync/deleteProfile';
import { useLink } from '@/sync/link';
import { db } from '@/sync/remote';

/**
 * Deleting a child profile, rebuilt after the retired ProfileDeletion sheet:
 * `DeletionProgress` keeps the cleanup retries that used to run in the root layout (now that the
 * layout carries no providers), and `DeleteProfileCard` is the confirm-then-delete flow.
 * Both speak SenTra; neither ever deletes without an explicit confirm.
 */

/** Watches for profiles whose cleanup is still pending and finishes it while a parent is online. */
export function DeletionProgress() {
  const { role, status, familyId } = useLink();
  const [message, setMessage] = useState('');

  useEffect(() => {
    if (role !== 'parent' || status !== 'linked' || !familyId) return;
    const family = familyId;
    let active = true;
    let running = false;
    let jobs: string[] = [];
    let timer: ReturnType<typeof setTimeout> | undefined;
    let hadJobs = false;

    async function clean() {
      if (!active || running || !jobs.length) return;
      running = true;
      try {
        for (const child of [...jobs]) {
          if (!active) return;
          await finishProfileDeletion(db(), family, child);
        }
      } catch {
        if (active) setMessage('Cleanup was interrupted. SenTra will retry while a parent is online.');
      } finally {
        running = false;
        if (active && jobs.length) {
          clearTimeout(timer);
          timer = setTimeout(clean, 15000);
        }
      }
    }

    const pending = query(collection(db(), 'families', family, 'children'), where('pending', '==', true));
    const stop = onSnapshot(
      pending,
      { includeMetadataChanges: true },
      (snapshot) => {
        if (snapshot.metadata.fromCache || snapshot.metadata.hasPendingWrites) return;
        jobs = snapshot.docs.map((record) => record.id);
        if (jobs.length) {
          hadJobs = true;
          setMessage('Removing deleted profiles’ saved data…');
          void clean();
        } else setMessage(hadJobs ? 'Deleted profiles and their saved family data have been removed.' : '');
      },
      () => setMessage('Unable to check profile cleanup. Reopen SenTra when connected.'),
    );
    return () => {
      active = false;
      stop();
      clearTimeout(timer);
    };
  }, [role, status, familyId]);

  if (!message) return null;
  return (
    <Text tone="muted" accessibilityLiveRegion="polite" style={{ marginBottom: 8 }}>
      {message}
    </Text>
  );
}

/** Danger button → in-place confirmation → delete. Shows progress and errors inline. */
export function DeleteProfileCard({ family, child, name }: { family: string; child: string; name: string }) {
  const [confirm, setConfirm] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  async function remove() {
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      await deleteProfile(db(), family, child);
      router.replace('/(parent)/family');
    } catch {
      setError('Could not confirm deletion. Check the Family tab and retry if the profile is still listed.');
      setBusy(false);
    }
  }

  return (
    <>
      {busy ? (
        <Text accessibilityLiveRegion="polite">Removing family access…</Text>
      ) : confirm ? (
        <InlineConfirm
          title={`Permanently delete ${name}’s profile?`}
          detail="Every phone linked to this profile loses family access. SenTra erases its reports, photos, saved locations, requests and conversations. Keep a parent app online to finish cleanup."
          confirmLabel="Delete profile"
          onCancel={() => setConfirm(false)}
          onConfirm={remove}
        />
      ) : (
        <Button label="Delete child profile" variant="danger" onPress={() => setConfirm(true)} />
      )}
      {error ? (
        <Text tone="danger" accessibilityLiveRegion="polite">
          {error}
        </Text>
      ) : null}
    </>
  );
}