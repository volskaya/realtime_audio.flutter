## 0.0.12+lovelder.1 (fork)

* Fix Android AudioRecord read vs stop/release races by running all AudioRecord calls on a single HandlerThread with generation guards
* Route all MethodChannel invocations through a main-thread + isDisposed guarded sender and detach handler on dispose
* Synchronize ChunkAudioTrack queue, deliver chunk callbacks on main thread and join writer thread before release
* Deduplicate unchanged state messages and reuse a single MainScope for plugin permission requests

## 0.0.12

* Update build dependencies

## 0.0.11

* Update dependencies

## 0.0.1

* Initial release
