package com.streamarr.transcode.probe.container;

/** A container index whose structure the worker cannot read. */
public final class ContainerIndexException extends RuntimeException {

  public ContainerIndexException(String message) {
    super(message);
  }
}
