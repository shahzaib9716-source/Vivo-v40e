// react-native-get-random-values@2.1.0 ships no types: the module's whole contract is the
// side effect it performs (polyfilling crypto.getRandomValues), so an empty declaration is
// exactly right — see src/sync/secureEnvelope.ts, which `require`s it behind the runtime
// guard that keeps the polyfill out of web and Node.
declare module 'react-native-get-random-values';